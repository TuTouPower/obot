package com.obot.app.bridge

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothManager
import android.content.Context
import com.obot.app.agent.LocalBondClearResult
import com.obot.app.agent.PeripheralStatusSnapshot
import com.obot.app.agent.PeripheralUnpairCoordinator
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.agent.disconnectedPeripheralSnapshot
import com.obot.app.service.AutoRecoveryPreferences
import com.obot.app.ui.BluetoothPreflightState
import com.obot.app.ui.PeripheralCardState
import com.obot.app.ui.resolveBoundBoardInfo
import com.obot.app.ui.resolvePeripheralCardModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 覆盖 t0212 底层生产链路：
 * - BleGattTransport.onReadRemoteRssi / readRemoteRssi / 过期 GATT 守卫 / 断链清理；
 * - StandaloneAgentHost bindConnectedSessionLocked / onRssiRead / refreshPeripheralRssi /
 *   mergeRefreshedSnapshot 保留与断链清空 rssiDbm / 自动重连补读 RSSI；
 * - PeripheralUnpairCoordinator 的 USB 非 MAC 目标按 boardId 解析蓝牙绑定与失败不伪造清理；
 * - resolveBoundBoardInfo 以系统活跃绑定为唯一真相源、不凭陈旧快照伪造已绑未连；
 * - USB 手动断开后重建对账不自动重连、物理插拔恢复自动接管。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BleRssiAndUnpairCoordinatorTest {
    private fun app() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        app().getSharedPreferences("obot_ble", Context.MODE_PRIVATE).edit().clear().commit()
        app().getSharedPreferences("obot_auto_recovery", Context.MODE_PRIVATE).edit().clear().commit()
        StandaloneAgentHost.resetForTest()
        @Suppress("DEPRECATION")
        val adapter = BluetoothAdapter.getDefaultAdapter()
        @Suppress("DEPRECATION")
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(emptySet())
        shadowOf(app()).grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
        )
    }

    @After
    fun tearDown() {
        StandaloneAgentHost.resetForTest()
        StandaloneAgentHost.awaitReconnectExecutorForTest()
    }

    @Test
    fun `ble gatt transport onReadRemoteRssi guards active gatt status and clears on close`() {
        val transport = BleGattTransport(app())
        val device = app().getSystemService(BluetoothManager::class.java).adapter
            .getRemoteDevice("AA:BB:CC:DD:EE:49")
        val activeGatt = ShadowBluetoothGatt.newInstance(device)
        val foreignGatt = ShadowBluetoothGatt.newInstance(device)
        ReflectionHelpers.setField(transport, "gatt", activeGatt)
        ReflectionHelpers.getField<AtomicBoolean>(transport, "connected").set(true)
        val callback = ReflectionHelpers.getField<BluetoothGattCallback>(transport, "callback")
        val observed = mutableListOf<Int>()
        transport.onRssiRead = { observed += it }

        // 非当前 GATT 或非 GATT_SUCCESS 必须被守卫忽略。
        callback.onReadRemoteRssi(foreignGatt, -40, BluetoothGatt.GATT_SUCCESS)
        callback.onReadRemoteRssi(activeGatt, -45, BluetoothGatt.GATT_FAILURE)
        assertTrue(observed.isEmpty())
        assertNull(transport.lastRssiDbm)

        // 当前 GATT 成功读取更新 lastRssiDbm 并触发回调。
        callback.onReadRemoteRssi(activeGatt, -57, BluetoothGatt.GATT_SUCCESS)
        assertEquals(listOf(-57), observed)
        assertEquals(-57, transport.lastRssiDbm)

        // 断开连接或 close() 必须清空缓存并拒绝继续 readRemoteRssi()。
        transport.close()
        assertNull(transport.lastRssiDbm)
        assertFalse(transport.readRemoteRssi())
    }

    @Test
    fun `host wires onRssiRead preserves rssi across status refresh clears on disconnect and guards stale transport`() {
        val device = app().getSystemService(BluetoothManager::class.java).adapter
            .getRemoteDevice("AA:BB:CC:DD:EE:49")
        val activeTransport = BleGattTransport(app())
        val activeGatt = ShadowBluetoothGatt.newInstance(device)
        ReflectionHelpers.setField(activeTransport, "gatt", activeGatt)
        ReflectionHelpers.getField<AtomicBoolean>(activeTransport, "connected").set(true)
        val fakeClient = BleHidClient(
            object : HidTransport {
                override fun write(line: String): String = when {
                    line == "hello" || line.startsWith("hello ") -> "ok hello"
                    line.endsWith(" status") ->
                        """${line.substringBefore(' ')} ok {"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"board_id":"obot-l6cLxTXx"}"""
                    line.endsWith(" wake_list") -> """${line.substringBefore(' ')} ok {"active":null,"words":[]}"""
                    line.endsWith(" ota_info") -> """${line.substringBefore(' ')} err unsupported"""
                    else -> "${line.substringBefore(' ')} ok"
                }

                override fun state(): LinkState = LinkState.CONNECTED
                override fun close() = Unit
            },
        ).apply { connect() }
        val session = BleBridgeSession(
            transport = activeTransport,
            discovery = BleDeviceDiscovery(app()),
        )
        ReflectionHelpers.setField(session, "client", fakeClient)
        StandaloneAgentHost.hidInputMountedChecker = { true }
        // 模拟用户曾手动断开：进入生产 BLE 会话绑定路径（bindConnectedSessionLocked）后必须恢复自动重连资格。
        StandaloneAgentHost.disconnectPeripheral(app())
        assertTrue(AutoRecoveryPreferences.isPeripheralManuallyDisconnected(app()))
        assertFalse(AutoRecoveryPreferences.shouldAutoReconnectPeripheral(app(), hasBondedPeripheral = true))

        val bindMethod = StandaloneAgentHost::class.java.getDeclaredMethod(
            "bindConnectedSessionLocked",
            Context::class.java,
            BleBridgeSession::class.java,
            BleGattTransport::class.java,
        )
        bindMethod.isAccessible = true
        bindMethod.invoke(StandaloneAgentHost, app(), session, activeTransport)

        assertFalse("生产 BLE 建连必须清除手动断开标记", AutoRecoveryPreferences.isPeripheralManuallyDisconnected(app()))
        assertTrue(AutoRecoveryPreferences.shouldAutoReconnectPeripheral(app(), hasBondedPeripheral = true))
        assertNotNull("bindConnectedSessionLocked 必须安装 onRssiRead 回调", activeTransport.onRssiRead)
        val callback = ReflectionHelpers.getField<BluetoothGattCallback>(activeTransport, "callback")
        callback.onReadRemoteRssi(activeGatt, -61, BluetoothGatt.GATT_SUCCESS)
        assertEquals(-61, StandaloneAgentHost.peripheralState.value.rssiDbm)

        // refreshPeripheralRssi 走无锁读取，不会阻塞且在已连 GATT 上返回可达结果。
        StandaloneAgentHost.refreshPeripheralRssi()

        // mergeRefreshedSnapshot 在新快照不含 rssiDbm 时必须保留当前已测 RSSI。
        val mergeMethod = StandaloneAgentHost::class.java.getDeclaredMethod(
            "mergeRefreshedSnapshot",
            PeripheralStatusSnapshot::class.java,
            PeripheralStatusSnapshot::class.java,
        )
        mergeMethod.isAccessible = true
        val merged = mergeMethod.invoke(
            StandaloneAgentHost,
            StandaloneAgentHost.peripheralState.value,
            PeripheralStatusSnapshot(connected = true, mode = HidMode.BLE_ABS, boardId = "obot-l6cLxTXx", rssiDbm = null),
        ) as PeripheralStatusSnapshot
        assertEquals(-61, merged.rssiDbm)

        // 过期 transport 触发旧 onRssiRead 不得污染新快照。
        val staleHandler = activeTransport.onRssiRead!!
        val newerTransport = BleGattTransport(app())
        ReflectionHelpers.setField(StandaloneAgentHost, "transport", newerTransport)
        staleHandler.invoke(-99)
        assertEquals("过期 transport 的 RSSI 回调必须被丢弃", -61, StandaloneAgentHost.peripheralState.value.rssiDbm)

        // 断链快照必须清空 rssiDbm。
        val dropped = disconnectedPeripheralSnapshot(StandaloneAgentHost.peripheralState.value, "disconnected")
        assertNull(dropped.rssiDbm)
    }

    @Test
    fun `usb unpair resolves matching bluetooth bond by boardId and failed removeBond reports failure honestly`() {
        @Suppress("DEPRECATION")
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val bonded = adapter.getRemoteDevice("AA:BB:CC:84:C7:BB")
        shadowOf(bonded).setName("obot-8uNeAugj")
        shadowOf(adapter).setBondedDevices(setOf(bonded))
        BleDeviceDiscovery(app()).remember("AA:BB:CC:84:C7:BB")

        // 1) USB 地址 "usb:42" 并非 MAC，必须按 boardId 解析出真实蓝牙 MAC 并清记忆地址。
        val removed = CopyOnWriteArrayList<String?>()
        PeripheralUnpairCoordinator.systemBondRemover = { _, mac ->
            removed += mac
            true
        }
        val okResult = PeripheralUnpairCoordinator.clearLocalBondRecords(
            appContext = app(),
            targetBleMac = "usb:42",
            boardId = "obot-8uNeAugj",
        )
        assertEquals(LocalBondClearResult.CLEARED, okResult)
        assertEquals(listOf("AA:BB:CC:84:C7:BB"), removed)
        assertNull(BleDeviceDiscovery(app()).lastAddress())

        // 2) 系统 removeBond 失败不得伪报成功（clearedLocalBond 必为 false）。
        BleDeviceDiscovery(app()).remember("AA:BB:CC:84:C7:BB")
        PeripheralUnpairCoordinator.systemBondRemover = { _, _ -> false }
        val failResult = PeripheralUnpairCoordinator.clearLocalBondRecords(
            appContext = app(),
            targetBleMac = "AA:BB:CC:84:C7:BB",
            boardId = "obot-8uNeAugj",
        )
        assertEquals(LocalBondClearResult.FAILED, failResult)
        assertEquals("移除失败时不应假装清理记忆地址", "AA:BB:CC:84:C7:BB", BleDeviceDiscovery(app()).lastAddress())

        // 3) 多板防串板：USB 连接未配对的板 B 时不得拿板 A 的蓝牙 MAC 或擦掉板 A 记忆地址。
        val usbBoardB = PeripheralStatusSnapshot(
            connected = true,
            mode = HidMode.USB_ABS,
            transport = ControlTransport.USB_CDC,
            boardId = "obot-00222222",
            deviceAddress = "usb:99",
        )
        val usbBoardBModel = resolvePeripheralCardModel(
            snapshot = usbBoardB,
            preflight = BluetoothPreflightState.READY,
            bondedDevices = listOf(bonded),
            bundledManifests = emptyMap(),
            lastRememberedAddress = "AA:BB:CC:84:C7:BB",
        )
        assertEquals("USB 板 B 无同名蓝牙绑定时地址应为空，禁止串用板 A MAC", "", usbBoardBModel.boundBoard?.address)
        val boardBResult = PeripheralUnpairCoordinator.clearLocalBondRecords(
            appContext = app(),
            targetBleMac = "usb:99",
            boardId = "obot-00222222",
        )
        assertEquals(LocalBondClearResult.NOTHING_TO_CLEAR, boardBResult)
        assertEquals("解绑 USB 板 B 不得误删板 A 的记忆地址", "AA:BB:CC:84:C7:BB", BleDeviceDiscovery(app()).lastAddress())
        BleDeviceDiscovery(app()).forget("11:22:33:44:55:66")
        assertEquals("forget(他板MAC) 不得误删当前记忆地址", "AA:BB:CC:84:C7:BB", BleDeviceDiscovery(app()).lastAddress())
    }

    @Test
    fun `unpair snapshot reports zero pairing window remaining when board window reopened`() {
        // t0211 起无主人配对窗持续开窗（无 180 秒超时），固件恒报 remaining=0；
        // 解绑快照必须同语义，不得残留旧 180 秒倒计时。
        val reopened = PeripheralUnpairCoordinator.unpairSnapshot(boardWindowReopened = true)
        assertTrue(reopened.pairingWindowOpen == true)
        assertEquals(0, reopened.pairingWindowRemainingSec)

        val notReopened = PeripheralUnpairCoordinator.unpairSnapshot(boardWindowReopened = false)
        assertNull(notReopened.pairingWindowOpen)
        assertNull(notReopened.pairingWindowRemainingSec)
    }

    @Test
    fun `resolveBoundBoardInfo never fabricates bound state from stale usb or unbonded snapshot`() {
        val staleUsbSnapshot = PeripheralStatusSnapshot(
            connected = false,
            boardId = "obot-8uNeAugj",
            deviceAddress = "usb:42",
            blePaired = true,
        )
        assertNull(
            "无系统蓝牙绑定时，拔出 USB 残留快照不得伪造已绑未连态",
            resolveBoundBoardInfo(staleUsbSnapshot, bondedDevices = emptyList()),
        )
        val model = resolvePeripheralCardModel(
            snapshot = staleUsbSnapshot,
            preflight = BluetoothPreflightState.READY,
            bondedDevices = emptyList(),
            bundledManifests = emptyMap(),
        )
        assertEquals(PeripheralCardState.UNBOUND, model.state)
        assertEquals("未连接", model.statusText)

        // 多板场景：陈旧快照指向旧板，但活跃蓝牙绑定只有新板时，板号与 MAC 必须同源指向新板。
        @Suppress("DEPRECATION")
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val boardB = adapter.getRemoteDevice("AA:BB:CC:11:22:33")
        shadowOf(boardB).setName("obot-CcNADXFr")
        val resolved = resolveBoundBoardInfo(
            snapshot = PeripheralStatusSnapshot(connected = false, boardId = "obot-00999999", deviceAddress = "AA:BB:CC:99:99:99"),
            bondedDevices = listOf(boardB),
        )
        assertNotNull(resolved)
        assertEquals("obot-CcNADXFr", resolved!!.boardId)
        assertEquals("AA:BB:CC:11:22:33", resolved.address)
    }

    private fun wiredSource(endpoint: UsbSerialEndpoint, key: UsbPeripheralKey): WiredEndpointSource =
        object : WiredEndpointSource {
            override fun acquire(context: Context, requestPermission: Boolean): WiredEndpointCandidate =
                WiredEndpointCandidate(endpoint, key)
        }

    @Test
    fun `manual usb disconnect suppresses ensureUsbWatcher reconcile until physical replug`() {
        val usb = FakeUsbFirmwareEndpoint(token = "")
        val key = UsbPeripheralKey(deviceId = 7, vendorId = UsbCdcDeviceFilter.ESPRESSIF_VENDOR_ID, productId = 0x1001)
        StandaloneAgentHost.installTestWiredEndpointSource(wiredSource(usb, key))
        val attached = StandaloneAgentHost.attachWiredControl(app(), usb, deviceKey = key)
        assertTrue(attached.connected)

        // 手动断开 USB 后，Activity 重建触发的 ensureUsbWatcher (deviceKey=null 对账) 不得立即重连。
        StandaloneAgentHost.disconnectPeripheral(app())
        assertFalse(StandaloneAgentHost.peripheralState.value.connected)
        assertTrue(usb.closed)

        val usb2 = FakeUsbFirmwareEndpoint(token = "")
        StandaloneAgentHost.installTestWiredEndpointSource(wiredSource(usb2, key))
        StandaloneAgentHost.ensureUsbWatcher(app())
        StandaloneAgentHost.awaitReconnectExecutorForTest()
        assertFalse("手动断开 USB 后重建对账不得自动重连", StandaloneAgentHost.peripheralState.value.connected)

        // 物理插拔广播携带真实 deviceKey 后恢复正常接管。
        StandaloneAgentHost.handleUsbAttached(app(), key)
        assertTrue("物理新插线必须恢复有线接管", StandaloneAgentHost.peripheralState.value.connected)
    }
}
