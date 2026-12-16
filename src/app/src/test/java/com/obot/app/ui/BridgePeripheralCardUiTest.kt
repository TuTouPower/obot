package com.obot.app.ui

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.Parcelable
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.obot.app.R
import com.obot.app.agent.InMemorySecretStore
import com.obot.app.agent.PeripheralStatusSnapshot
import com.obot.app.agent.PeripheralUnpairCoordinator
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.bridge.BleDeviceDiscovery
import com.obot.app.bridge.BleHidClient
import com.obot.app.bridge.BoardProfiles
import com.obot.app.bridge.BundledFirmwareManifest
import com.obot.app.bridge.BundledFirmwareManifests
import com.obot.app.bridge.ControlTransport
import com.obot.app.bridge.FakeUsbFirmwareEndpoint
import com.obot.app.bridge.HidMode
import com.obot.app.bridge.HidTransport
import com.obot.app.bridge.LinkState
import com.obot.app.bridge.OtaTransport
import com.obot.app.bridge.UsbCdcDeviceFilter
import com.obot.app.bridge.UsbPeripheralKey
import com.obot.app.service.AccessibilitySnapshot
import com.obot.app.service.AutoRecoveryPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BridgePeripheralCardUiTest {
    private val secrets = InMemorySecretStore()
    private val activities = mutableListOf<AppCompatActivity>()

    @Before
    fun setUp() {
        val app = app()
        app.getSharedPreferences("local_agent", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("obot_ble", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("obot_auto_recovery", Context.MODE_PRIVATE).edit().clear().commit()
        BridgeHomeActivity.secretStoreFactory = { secrets }
        BridgeHomeActivity.accessibilitySnapshotProvider = {
            AccessibilitySnapshot(
                serviceBound = true,
                enabledServices = "com.obot.app/.service.ObotAccessibilityService",
                hasWriteSecureSettings = true,
                notificationsEnabled = true,
            )
        }
        StandaloneAgentHost.resetForTest()
        enableBluetoothReady()
    }

    @After
    fun tearDown() {
        activities.forEach { runCatching { it.finish() } }
        activities.clear()
        BridgeHomeActivity.clearTestOverrides()
        StandaloneAgentHost.resetForTest()
        StandaloneAgentHost.awaitReconnectExecutorForTest()
    }

    private fun app() = RuntimeEnvironment.getApplication()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun await(predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline) {
            idle()
            if (predicate()) return
            Thread.sleep(15)
        }
        assertTrue("等待条件超时", predicate())
    }

    @Suppress("DEPRECATION")
    private fun enableBluetoothReady() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(emptySet())
        shadowOf(app()).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    }

    @Suppress("DEPRECATION")
    private fun setBondedBoard(name: String, address: String): BluetoothDevice {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val device = adapter.getRemoteDevice(address)
        shadowOf(device).setName(name)
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        shadowOf(adapter).setBondedDevices(setOf(device))
        return device
    }

    private fun launch(): BridgeHomeActivity {
        val controller = Robolectric.buildActivity(BridgeHomeActivity::class.java).setup()
        activities += controller.get()
        idle()
        return controller.get()
    }

    private fun makeEsp32Image(version: String, profile: String): ByteArray {
        val bytes = ByteArray(2048) { 0x5A }
        bytes[0] = 0xE9.toByte(); bytes[1] = 6
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(12, 0x0009); putInt(32, 0xABCD5432.toInt())
        }
        val meta = "OBOT_FW_META:ver=$version;profile=$profile;".toByteArray(Charsets.UTF_8)
        System.arraycopy(meta, 0, bytes, 160, meta.size)
        return bytes
    }

    private fun testManifests(version: String, imageBytes: ByteArray = makeEsp32Image(version, BoardProfiles.GENERIC_4M)): BundledFirmwareManifests {
        val sha = MessageDigest.getInstance("SHA-256").digest(imageBytes).joinToString("") { "%02x".format(it) }
        fun m(profile: String) = BundledFirmwareManifest(
            schema = 2, boardProfile = profile, version = version, chip = "esp32-s3", chipId = 0x0009,
            fileName = "firmware_$profile.bin", sizeBytes = imageBytes.size, sha256 = sha,
            maxBytes = BoardProfiles.maxBytesFor(profile),
        )
        return BundledFirmwareManifests(mapOf(BoardProfiles.GENERIC_4M to m(BoardProfiles.GENERIC_4M), BoardProfiles.VOICE_16M to m(BoardProfiles.VOICE_16M)))
    }

    private class RecordingHidTransport(private val rejectUnpair: Boolean = false) : HidTransport {
        val writes = CopyOnWriteArrayList<String>()
        @Volatile var currentState = LinkState.CONNECTED

        override fun write(line: String): String {
            writes += line
            if (line == "hello" || line.startsWith("hello ")) return "ok hello"
            val id = line.substringBefore(' ')
            if (rejectUnpair && line.endsWith(" unpair")) return "$id err unpair refused"
            return "$id ok"
        }

        override fun state(): LinkState = currentState
        override fun close() { currentState = LinkState.DISCONNECTED }
    }

    @Test
    fun `unbound state shows dual entry and unbonded qr scan pairs then bond broadcast auto connects`() {
        val connectedAddresses = CopyOnWriteArrayList<String?>()
        val connectDone = CountDownLatch(1)
        BridgeHomeActivity.boardConnector = { _, address ->
            connectedAddresses += address
            connectDone.countDown()
            PeripheralStatusSnapshot(
                connected = true, hidReady = true, mode = HidMode.BLE_ABS,
                transport = ControlTransport.BLE_GATT, boardId = "obot-l6cLxTXx",
                deviceAddress = address, linkSummary = "外设已连接（模式：ble_abs）",
            )
        }

        val activity = launch()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.cardBridgePeripheral).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.vBridgePeripheralDot).visibility)
        assertEquals("未连接", activity.findViewById<TextView>(R.id.tvBridgePeripheralStatus).text.toString())
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btnBridgeScanBoard).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btnBridgePickBoard).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.rowBridgeBoundActions).visibility)

        // 1) 直点「蓝牙设备」打开底部选板抽屉；重开时不误伤新弹窗引用。
        activity.findViewById<Button>(R.id.btnBridgePickBoard).performClick()
        idle()
        val firstSheet = ShadowDialog.getLatestDialog() as? BottomSheetDialog
        assertNotNull("点击蓝牙设备必须弹出底部抽屉", firstSheet)
        assertTrue(firstSheet!!.isShowing)
        activity.findViewById<Button>(R.id.btnBridgePickBoard).performClick()
        idle()
        val secondSheet = ShadowDialog.getLatestDialog() as? BottomSheetDialog
        assertNotNull(secondSheet)
        assertTrue("重开选板抽屉后新弹窗必须保持打开", secondSheet!!.isShowing)
        val sheetField = BridgeHomeActivity::class.java.getDeclaredField("boardSheet").apply { isAccessible = true }
        assertEquals("旧弹窗异步 dismiss 不得清空新弹窗引用", secondSheet, sheetField.get(activity))
        secondSheet.dismiss()
        idle()

        // 2) 未配对设备扫码返回 MAC：拉起 createBond()（尚未提前建连），收缺省坏广播忽略，收 BOND_BONDED 后自动建连。
        @Suppress("DEPRECATION")
        val targetDevice = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:49")
        shadowOf(targetDevice).setBondState(BluetoothDevice.BOND_NONE)
        shadowOf(targetDevice).setCreatedBond(true)
        activity.findViewById<Button>(R.id.btnBridgeScanBoard).performClick()
        val scanLaunch = shadowOf(activity).nextStartedActivityForResult
        assertEquals(QrScanActivity::class.java.name, scanLaunch.intent.component?.className)
        shadowOf(activity).receiveResult(
            scanLaunch.intent, Activity.RESULT_OK,
            Intent().putExtra(QrScanActivity.EXTRA_MAC, "aa:bb:cc:dd:ee:49"),
        )
        idle()
        val pendingField = BridgeHomeActivity::class.java.getDeclaredField("pendingBondAddress").apply { isAccessible = true }
        assertTrue(
            "未配对扫码后必须拉起系统配对弹窗，实际=${ShadowToast.getTextOfLatestToast()}",
            ShadowToast.getTextOfLatestToast().orEmpty().contains("配对弹窗"),
        )
        assertEquals("AA:BB:CC:DD:EE:49", pendingField.get(activity))
        assertTrue("配对完成前不得提前建连", connectedAddresses.isEmpty())

        // 缺少 EXTRA_BOND_STATE 的异常广播不得误清 pendingBondAddress。
        app().sendBroadcast(
            Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(BluetoothDevice.EXTRA_DEVICE, targetDevice as Parcelable),
        )
        idle()
        assertEquals("AA:BB:CC:DD:EE:49", pendingField.get(activity))

        // 系统广播 BOND_BONDED 后由 bondStateReceiver 自动触发建连并清 pendingBondAddress。
        shadowOf(targetDevice).setBondState(BluetoothDevice.BOND_BONDED)
        app().sendBroadcast(
            Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(BluetoothDevice.EXTRA_DEVICE, targetDevice as Parcelable)
                .putExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_BONDED),
        )
        idle()
        assertTrue(connectDone.await(3, TimeUnit.SECONDS))
        assertEquals(listOf("AA:BB:CC:DD:EE:49"), connectedAddresses)
        assertNull(pendingField.get(activity))

        // 配对取消（BOND_BONDING -> BOND_NONE）同步清理 pendingBondAddress。
        pendingField.set(activity, "AA:BB:CC:DD:EE:49")
        app().sendBroadcast(
            Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(BluetoothDevice.EXTRA_DEVICE, targetDevice as Parcelable)
                .putExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.BOND_BONDING)
                .putExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE),
        )
        idle()
        assertNull(pendingField.get(activity))
    }

    @Test
    fun `pairing requires unpairing first and reconnect keeps pairing hidden`() {
        val address = "AA:BB:CC:DD:EE:49"
        setBondedBoard("obot-l6cLxTXx", address)
        val connections = CopyOnWriteArrayList<String?>()
        BridgeHomeActivity.boardConnector = { _, target ->
            connections += target
            val connected = PeripheralStatusSnapshot(
                connected = true, hidReady = true, mode = HidMode.BLE_ABS,
                transport = ControlTransport.BLE_GATT, boardId = "obot-l6cLxTXx",
                deviceName = "obot-l6cLxTXx", deviceAddress = target, rssiDbm = -54,
            )
            StandaloneAgentHost.installTestPeripheral(
                client = BleHidClient(RecordingHidTransport()).apply { connect() },
                snapshot = connected,
            )
            connected
        }
        val activity = launch()
        val dot = activity.findViewById<View>(R.id.vBridgePeripheralDot)
        val pairing = activity.findViewById<View>(R.id.rowBridgePairingActions)
        val connect = activity.findViewById<Button>(R.id.btnBridgeConnect)
        val disconnect = activity.findViewById<Button>(R.id.btnBridgeDisconnect)
        val unpair = activity.findViewById<Button>(R.id.btnBridgeUnpair)
        assertEquals(View.VISIBLE, dot.visibility)
        assertEquals(ContextCompat.getColor(app(), R.color.text_muted), dot.backgroundTintList?.defaultColor)
        assertTrue(activity.findViewById<TextView>(R.id.tvBridgePeripheralStatus).text.contains("obot-l6cLxTXx"))
        assertEquals(View.VISIBLE, connect.visibility)
        assertEquals(View.VISIBLE, unpair.visibility)
        assertEquals(View.GONE, disconnect.visibility)
        assertEquals(View.GONE, pairing.visibility)

        connect.performClick()
        await { dot.backgroundTintList?.defaultColor == ContextCompat.getColor(app(), R.color.status_ready_fg) }
        assertEquals(listOf(address), connections)
        assertEquals(View.GONE, connect.visibility)
        assertEquals(View.VISIBLE, disconnect.visibility)
        assertEquals(View.VISIBLE, unpair.visibility)
        assertEquals(View.GONE, pairing.visibility)
    }

    @Test
    fun `unpair cancel keeps state while confirm clears bond and failed unpair preserves connected state`() {
        setBondedBoard("obot-l6cLxTXx", "AA:BB:CC:DD:EE:49")
        BleDeviceDiscovery(app()).remember("AA:BB:CC:DD:EE:49")
        val failingTransport = RecordingHidTransport(rejectUnpair = true)
        val failingClient = BleHidClient(failingTransport).apply { connect() }
        StandaloneAgentHost.installTestPeripheral(
            client = failingClient,
            snapshot = PeripheralStatusSnapshot(
                connected = true, hidReady = true, mode = HidMode.BLE_ABS,
                transport = ControlTransport.BLE_GATT, boardId = "obot-l6cLxTXx",
                deviceName = "obot-l6cLxTXx", deviceAddress = "AA:BB:CC:DD:EE:49", blePaired = true,
            ),
        )
        val removedTargets = CopyOnWriteArrayList<String?>()
        PeripheralUnpairCoordinator.systemBondRemover = { _, address ->
            removedTargets += address
            @Suppress("DEPRECATION")
            shadowOf(BluetoothAdapter.getDefaultAdapter()).setBondedDevices(emptySet())
            true
        }

        val activity = launch()
        // 1) 点解绑先弹二次确认框；点取消不发 unpair、不改状态。
        activity.findViewById<Button>(R.id.btnBridgeUnpair).performClick()
        idle()
        val cancelDialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertFalse(failingTransport.writes.any { it.endsWith(" unpair") })
        cancelDialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertTrue(StandaloneAgentHost.peripheralState.value.connected)
        assertTrue(removedTargets.isEmpty())

        // 2) 板端拒绝 unpair（失败路径）：等待 IO 与主线程 finally 完整落定，验证不伪造未绑态、不移除本机绑定、保持已连态。
        val btnUnpair = activity.findViewById<Button>(R.id.btnBridgeUnpair)
        btnUnpair.performClick()
        idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await {
            failingTransport.writes.any { it.endsWith(" unpair") } &&
                StandaloneAgentHost.peripheralState.value.lastError.orEmpty().contains("unpair refused") &&
                btnUnpair.isEnabled
        }
        assertTrue("板端拒绝 unpair 时必须保持已连态", StandaloneAgentHost.peripheralState.value.connected)
        assertTrue("板端拒绝 unpair 不得移除系统绑定", removedTargets.isEmpty())

        // 3) 正常板确认解绑：下发 unpair、清系统绑定与记忆地址、面板回未绑态。
        val okTransport = RecordingHidTransport()
        val okClient = BleHidClient(okTransport).apply { connect() }
        StandaloneAgentHost.installTestPeripheral(
            client = okClient,
            snapshot = StandaloneAgentHost.peripheralState.value,
        )
        btnUnpair.performClick()
        idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        awaitUnpairSettled(activity, removedTargets)
        assertTrue(okTransport.writes.any { it.endsWith(" unpair") })
        assertEquals(listOf("AA:BB:CC:DD:EE:49"), removedTargets)
        assertNull(BleDeviceDiscovery(app()).lastAddress())
        assertEquals(false, StandaloneAgentHost.peripheralState.value.blePaired)
        assertEquals(true, StandaloneAgentHost.peripheralState.value.pairingWindowOpen)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.vBridgePeripheralDot).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.rowBridgePairingActions).visibility)
    }

    @Test
    fun `confirmed unpair while bound disconnected supports offline and online board reopen paths`() {
        setBondedBoard("obot-l6cLxTXx", "AA:BB:CC:DD:EE:49")
        BleDeviceDiscovery(app()).remember("AA:BB:CC:DD:EE:49")
        val removedTargets = CopyOnWriteArrayList<String?>()
        PeripheralUnpairCoordinator.offlineUnpairAttemptOverride = { _, _ -> false }
        PeripheralUnpairCoordinator.systemBondRemover = { _, address -> removedTargets += address; true }

        val activity = launch()
        activity.findViewById<Button>(R.id.btnBridgeUnpair).performClick()
        idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        awaitUnpairSettled(activity, removedTargets)
        assertEquals(listOf("AA:BB:CC:DD:EE:49"), removedTargets)
        assertNull(BleDeviceDiscovery(app()).lastAddress())

        // 在线短连成功通知板子重开配对窗路径。
        removedTargets.clear()
        setBondedBoard("obot-l6cLxTXx", "AA:BB:CC:DD:EE:49")
        val onlineReopenCalled = CopyOnWriteArrayList<String>()
        PeripheralUnpairCoordinator.offlineUnpairAttemptOverride = { _, mac ->
            onlineReopenCalled += mac
            true
        }
        val activity2 = launch()
        activity2.findViewById<Button>(R.id.btnBridgeUnpair).performClick()
        idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        awaitUnpairSettled(activity2, removedTargets)
        assertEquals(listOf("AA:BB:CC:DD:EE:49"), onlineReopenCalled)
        assertEquals(true, StandaloneAgentHost.peripheralState.value.pairingWindowOpen)
    }

    @Test
    fun `connected ble disconnect suppresses auto reconnect and usb disconnect tears down wired session`() {
        setBondedBoard("obot-l6cLxTXx", "AA:BB:CC:DD:EE:49")
        AutoRecoveryPreferences.markPeripheralConnected(app())
        StandaloneAgentHost.installTestPeripheral(
            client = BleHidClient(RecordingHidTransport()).apply { connect() },
            snapshot = PeripheralStatusSnapshot(
                connected = true, hidReady = true, mode = HidMode.BLE_ABS,
                transport = ControlTransport.BLE_GATT, boardId = "obot-l6cLxTXx",
                deviceName = "obot-l6cLxTXx", deviceAddress = "AA:BB:CC:DD:EE:49", rssiDbm = -58,
            ),
        )
        val controller = Robolectric.buildActivity(BridgeHomeActivity::class.java).setup()
        val activity = controller.get()
        activities += activity
        idle()
        val dot = activity.findViewById<View>(R.id.vBridgePeripheralDot)
        assertEquals(ContextCompat.getColor(app(), R.color.status_ready_fg), dot.backgroundTintList?.defaultColor)

        val scheduled = CopyOnWriteArrayList<() -> Unit>()
        StandaloneAgentHost.autoReconnectScheduler = { _, task -> scheduled += task; ({}) }
        activity.findViewById<Button>(R.id.btnBridgeDisconnect).performClick()
        idle()
        assertFalse(StandaloneAgentHost.peripheralState.value.connected)
        assertTrue(AutoRecoveryPreferences.isPeripheralManuallyDisconnected(app()))
        assertFalse(AutoRecoveryPreferences.shouldAutoReconnectPeripheral(app(), hasBondedPeripheral = true))
        assertEquals(ContextCompat.getColor(app(), R.color.text_muted), dot.backgroundTintList?.defaultColor)
        controller.pause().resume()
        idle()
        assertTrue("手动断开后回到前台不得调度自动重连", scheduled.isEmpty())

        // USB 真实有线会话：验证直连板号、隐藏 BLE 信号、以及真实点击「断开」关闭有线传输。
        @Suppress("DEPRECATION")
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setBondedDevices(emptySet())
        val usbEndpoint = FakeUsbFirmwareEndpoint(token = "")
        val key = UsbPeripheralKey(deviceId = 42, vendorId = UsbCdcDeviceFilter.ESPRESSIF_VENDOR_ID, productId = 0x1001)
        val wiredSnap = StandaloneAgentHost.attachWiredControl(app(), usbEndpoint, deviceKey = key)
        assertTrue(wiredSnap.connected)
        idle()
        val status = activity.findViewById<TextView>(R.id.tvBridgePeripheralStatus)
        assertTrue("USB 已连须显示有线直连，实际=${status.text}", status.text.toString().startsWith("USB 有线直连"))
        assertEquals(View.VISIBLE, activity.findViewById<Button>(R.id.btnBridgeDisconnect).visibility)
        activity.findViewById<Button>(R.id.btnBridgeDisconnect).performClick()
        idle()
        assertTrue("点击 USB 断开必须关闭底层 USB 端点", usbEndpoint.closed)
        assertFalse(StandaloneAgentHost.peripheralState.value.connected)
        assertEquals("未连接", status.text.toString())

        // t0203 冲突分类回归：mode=USB_ABS 且残留旧 transport=BLE_GATT 时仍判 USB 有线直连且保留断开/解绑。
        StandaloneAgentHost.installTestPeripheralSnapshot(
            PeripheralStatusSnapshot(
                connected = true, mode = HidMode.USB_ABS, transport = ControlTransport.BLE_GATT,
                boardId = "obot-8uNeAugj", deviceAddress = "usb:42", rssiDbm = -49,
            ),
        )
        idle()
        assertEquals("USB 有线直连 · obot-8uNeAugj", status.text.toString())
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btnBridgeDisconnect).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btnBridgeUnpair).visibility)

        // mode=UNKNOWN + transport=USB_CDC 回退分类 + USB 解绑按 boardId 清理同板蓝牙绑定。
        setBondedBoard("obot-8uNeAugj", "AA:BB:CC:84:C7:BB")
        BleDeviceDiscovery(app()).remember("AA:BB:CC:84:C7:BB")
        val removed = CopyOnWriteArrayList<String?>()
        PeripheralUnpairCoordinator.systemBondRemover = { _, mac ->
            removed += mac
            @Suppress("DEPRECATION")
            shadowOf(BluetoothAdapter.getDefaultAdapter()).setBondedDevices(emptySet())
            true
        }
        val usbTx = RecordingHidTransport()
        StandaloneAgentHost.installTestPeripheral(
            client = BleHidClient(usbTx).apply { connect() },
            snapshot = PeripheralStatusSnapshot(
                connected = true, mode = HidMode.UNKNOWN, transport = ControlTransport.USB_CDC,
                boardId = "obot-8uNeAugj", deviceAddress = "usb:42", rssiDbm = -49,
            ),
        )
        idle()
        assertEquals("USB 有线直连 · obot-8uNeAugj", status.text.toString())
        activity.findViewById<Button>(R.id.btnBridgeUnpair).performClick()
        idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        awaitUnpairSettled(activity, removed)
        assertTrue(usbTx.writes.any { it.endsWith(" unpair") })
        assertEquals(listOf("AA:BB:CC:84:C7:BB"), removed)
        assertNull(BleDeviceDiscovery(app()).lastAddress())
    }

    @Test
    fun `firmware upgrade button follows version comparison reacts to ota flow and starts upgrade when newer`() {
        val imageBytes = makeEsp32Image("0.5.1", BoardProfiles.GENERIC_4M)
        StandaloneAgentHost.installTestBundledFirmware(testManifests("0.5.1", imageBytes), imageBytes)
        StandaloneAgentHost.refreshBundledFirmware(app())

        // 1) 外设旧版（0.5.0 < 0.5.1）：显示升级入口，点击真正启动内置 OTA 链路。
        val otaStarted = CountDownLatch(1)
        StandaloneAgentHost.installTestOtaTransport { _ ->
            otaStarted.countDown()
            object : OtaTransport {
                override fun isConnected(): Boolean = true
                override fun maxChunkPayloadBytes(): Int = 496
                override fun sendControl(command: String): String = "err aborted_for_test"
                override fun writeDataChunk(packet: ByteArray, withResponse: Boolean) = Unit
                override fun flushAck(expectedTotal: Int, windowAckExpected: Boolean, timeoutMs: Long): String = "ack $expectedTotal"
                override fun waitRebootAndReconnect(timeoutMs: Long): Boolean = false
            }
        }
        StandaloneAgentHost.installTestPeripheral(
            client = BleHidClient(RecordingHidTransport()).apply { connect() },
            snapshot = PeripheralStatusSnapshot(
                connected = true, mode = HidMode.BLE_ABS, transport = ControlTransport.BLE_GATT,
                boardId = "obot-l6cLxTXx", fwVersion = "0.5.0", boardProfile = BoardProfiles.GENERIC_4M,
            ),
        )
        val activity = launch()
        val upgrade = activity.findViewById<Button>(R.id.btnBridgeFirmwareUpgrade)
        assertEquals(View.VISIBLE, upgrade.visibility)
        assertEquals("升级", upgrade.text.toString())
        assertEquals(ContextCompat.getColor(app(), R.color.ota_upgrade_blue), upgrade.currentTextColor)
        upgrade.performClick()
        idle()
        assertTrue("新版固件点击必须真正触发内置 OTA 传输", otaStarted.await(3, TimeUnit.SECONDS))
        await { !StandaloneAgentHost.otaState.value.active }

        // 2) 同版（0.5.1 == 0.5.1）与外设更新（0.6.0 > 0.5.1）：隐藏升级入口。
        StandaloneAgentHost.installTestPeripheralSnapshot(
            PeripheralStatusSnapshot(
                connected = true, mode = HidMode.BLE_ABS, transport = ControlTransport.BLE_GATT,
                boardId = "obot-l6cLxTXx", fwVersion = "0.5.1", boardProfile = BoardProfiles.GENERIC_4M,
            ),
        )
        idle()
        assertEquals("同版固件不得显示升级入口", View.GONE, upgrade.visibility)
        StandaloneAgentHost.installTestPeripheralSnapshot(
            PeripheralStatusSnapshot(
                connected = true, mode = HidMode.BLE_ABS, transport = ControlTransport.BLE_GATT,
                boardId = "obot-l6cLxTXx", fwVersion = "0.6.0", boardProfile = BoardProfiles.GENERIC_4M,
            ),
        )
        idle()
        assertEquals("外设版本高于内置固件不得显示升级入口", View.GONE, upgrade.visibility)

        // 切回 0.5.1 并动态刷新内置固件清单至 0.6.0 后，otaState Flow 自动唤醒重绘令升级入口重新出现。
        StandaloneAgentHost.installTestPeripheralSnapshot(
            PeripheralStatusSnapshot(
                connected = true, mode = HidMode.BLE_ABS, transport = ControlTransport.BLE_GATT,
                boardId = "obot-l6cLxTXx", fwVersion = "0.5.1", boardProfile = BoardProfiles.GENERIC_4M,
            ),
        )
        idle()
        val image060 = makeEsp32Image("0.6.0", BoardProfiles.GENERIC_4M)
        StandaloneAgentHost.installTestBundledFirmware(testManifests("0.6.0", image060), image060)
        StandaloneAgentHost.refreshBundledFirmware(app())
        await { upgrade.visibility == View.VISIBLE && upgrade.text.toString() == "升级" }

        // 3) 版本未知（fwVersion 为空）：不显示升级入口，也不启动 OTA。
        StandaloneAgentHost.installTestPeripheralSnapshot(
            PeripheralStatusSnapshot(
                connected = true, mode = HidMode.BLE_ABS, transport = ControlTransport.BLE_GATT,
                boardId = "obot-l6cLxTXx", fwVersion = "", boardProfile = BoardProfiles.GENERIC_4M,
            ),
        )
        idle()
        assertEquals(View.GONE, upgrade.visibility)
        assertFalse(StandaloneAgentHost.otaState.value.active)
    }

    private fun awaitUnpairSettled(activity: BridgeHomeActivity, removed: List<*>) {
        val status = activity.findViewById<TextView>(R.id.tvBridgePeripheralStatus)
        val btnUnpair = activity.findViewById<Button>(R.id.btnBridgeUnpair)
        await {
            !StandaloneAgentHost.peripheralState.value.connected && removed.isNotEmpty() &&
                BleDeviceDiscovery(app()).lastAddress() == null && status.text.toString() == "未连接" && btnUnpair.isEnabled
        }
    }
}
