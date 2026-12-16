package com.obot.app.service

import com.obot.app.agent.testAgentConfig
import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import com.obot.app.R
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.InMemorySecretStore
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.PeripheralStatusSnapshot
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.bridge.HidMode
import com.obot.app.ui.AgentSettingsActivity
import com.obot.app.ui.MainActivity
import com.obot.app.ui.SettingsSheetKind
import com.obot.app.ui.TtsHealthProbe
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class SeamlessAutoRecoverAndReconnectTest {
    private var service: ServiceController<ObotAccessibilityService>? = null

    private class ReadyTtsProbe : TtsHealthProbe {
        override fun isEngineReady(): Boolean = true
        override fun isChineseOfflineAvailable(): Boolean = true
        override fun speakTestPhrase(text: String, onDone: () -> Unit, onError: (String) -> Unit) = onDone()
        override fun shutdown() = Unit
    }

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        AutoRecoveryPreferences.clearForTest(app)
        StandaloneAgentHost.resetForTest()
    }

    @After
    fun tearDown() {
        val app = RuntimeEnvironment.getApplication()
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setBondedDevices(emptySet())
        MainActivity.secretStoreFactory = null
        MainActivity.ttsProbeFactory = null
        MainActivity.accessibilityRebindRunner = null
        AgentSettingsActivity.secretStoreFactory = null
        ObotAccessibilityService.instance?.stopSharing()
        service?.destroy()
        AutoRecoveryPreferences.clearForTest(app)
        StandaloneAgentHost.resetForTest()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun bindAccessibilityService(): ServiceController<ObotAccessibilityService> {
        val ctrl = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        service = ctrl
        ReflectionHelpers.callInstanceMethod<Void>(ctrl.get(), "onServiceConnected")
        shadowOf(Looper.getMainLooper()).idle()
        return ctrl
    }

    @Test
    fun `auto reconnect eligibility ignores hid token so passwordless boards recover`() {
        val app = RuntimeEnvironment.getApplication()
        AutoRecoveryPreferences.clearForTest(app)
        AutoRecoveryPreferences.markPeripheralConnected(app)
        // 免口令链路（token 为空）只要已绑定并启用过自动重连就必须可恢复。
        assertTrue(AutoRecoveryPreferences.shouldAutoReconnectPeripheral(app, hasBondedPeripheral = true))
        assertFalse(AutoRecoveryPreferences.shouldAutoReconnectPeripheral(app, hasBondedPeripheral = false))
        AutoRecoveryPreferences.markPeripheralManuallyDisconnected(app)
        assertFalse(AutoRecoveryPreferences.shouldAutoReconnectPeripheral(app, hasBondedPeripheral = true))
    }

    @Test
    fun `persists standby intent across service kill, silently self-heals accessibility, and auto-restores standby until user explicitly stops`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        MainActivity.secretStoreFactory = { secrets }
        MainActivity.ttsProbeFactory = { _, _ -> ReadyTtsProbe() }
        LocalAgentStore(app, secrets).saveConfig(
            testAgentConfig(
                vlmBaseUrl = "https://vlm.example.com",
                vlmApiKey = "vlm-key",
                vlmModel = "gpt-4o",
            )
        )
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)

        // 1) 用户首次开启独立待命，记录随身待命偏好
        val firstSvc = bindAccessibilityService()
        firstSvc.get().startStandaloneStandby()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(AutoRecoveryPreferences.isAutoStandbyPreferred(app))
        assertEquals(StandbyMode.STANDALONE, ObotAccessibilityService.state.value.standbyMode)

        // 2) 模拟系统杀后台解绑无障碍服务（非用户主动停止）：偏好必须保留
        Settings.Secure.putString(
            app.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "com.other/.OtherService",
        )
        firstSvc.destroy()
        service = null
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(ObotAccessibilityService.instance)
        assertTrue("系统解绑服务不得清除用户的随身待命偏好", AutoRecoveryPreferences.isAutoStandbyPreferred(app))

        // 3) App 回到前台时静默自愈无障碍（写回 ENABLED_ACCESSIBILITY_SERVICES 且不弹系统设置页）
        Robolectric.buildActivity(MainActivity::class.java).setup().use { mainCtrl ->
            shadowOf(Looper.getMainLooper()).idle()
            assertNull("静默自愈期间不得强跳系统设置打断用户", shadowOf(mainCtrl.get()).nextStartedActivity)
            val enabledAfterHeal = Settings.Secure.getString(
                app.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
            assertTrue(
                "应自动将欧宝无障碍组件写回启用列表: $enabledAfterHeal",
                AccessibilitySelfHeal.isRegistered(enabledAfterHeal, AccessibilitySelfHeal.componentName(app)),
            )

            // 4) 系统完成无障碍重绑后，onServiceConnected 自动挂载独立待命，无需手动点击恢复
            bindAccessibilityService()
            assertTrue(ObotAccessibilityService.state.value.sharing)
            assertEquals(StandbyMode.STANDALONE, ObotAccessibilityService.state.value.standbyMode)
        }

        // 5) 用户主动点击通知栏「暂停/停止待命」后，清除自动待命偏好，下次服务重绑不再擅自恢复
        StopSharingReceiver().onReceive(app, Intent())
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(AutoRecoveryPreferences.isAutoStandbyPreferred(app))
        assertEquals(StandbyMode.NONE, ObotAccessibilityService.state.value.standbyMode)

        service?.destroy()
        service = null
        bindAccessibilityService()
        assertFalse(ObotAccessibilityService.state.value.sharing)
        assertEquals(StandbyMode.NONE, ObotAccessibilityService.state.value.standbyMode)
    }

    @Test
    fun `background peripheral auto-reconnect backs off exponentially, recovers on wake or power-on, and respects manual disconnect`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        AutoRecoveryPreferences.markPeripheralConnected(app)

        data class ScheduledTask(val delayMs: Long, var cancelled: Boolean = false, val task: () -> Unit)
        val queue = mutableListOf<ScheduledTask>()
        val attemptedTokens = mutableListOf<String>()
        var peripheralPoweredOn = false

        StandaloneAgentHost.bondedPeripheralChecker = { true }
        StandaloneAgentHost.autoReconnectScheduler = { delayMs, task ->
            val entry = ScheduledTask(delayMs = delayMs, task = task)
            queue += entry
            ({ entry.cancelled = true })
        }
        StandaloneAgentHost.autoReconnectConnector = { _ ->
            attemptedTokens += "attempt"
            if (peripheralPoweredOn) {
                PeripheralStatusSnapshot(
                    connected = true,
                    linkSummary = "外设已自动重连（ble_abs）",
                    mode = HidMode.BLE_ABS,
                )
            } else {
                PeripheralStatusSnapshot(connected = false, linkSummary = "未搜到外设")
            }
        }

        // 1) 开机广播或回到前台触发 0ms 立即重连；此时 ESP32 尚未上电，自动进入指数退避队列
        BootRecoveryReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(1, queue.size)
        assertEquals(0L, queue[0].delayMs)

        queue[0].task()
        assertEquals(listOf("attempt"), attemptedTokens)
        assertEquals(2, queue.size)
        assertEquals(4_000L, queue[1].delayMs)

        queue[1].task()
        assertEquals(3, queue.size)
        assertEquals(8_000L, queue[2].delayMs)

        // 2) ESP32 重新上电后，下一轮退避尝试无感重连成功并停止后续调度
        peripheralPoweredOn = true
        queue[2].task()
        assertEquals(3, attemptedTokens.size)
        assertEquals(3, queue.size)

        // 3) 用户主动断开外设后，取消在途重连且不再自动重连
        peripheralPoweredOn = false
        StandaloneAgentHost.triggerAutoReconnectIfEligible(app, reason = "screen_on")
        val pendingBeforeManualDisconnect = queue.last()
        assertFalse(pendingBeforeManualDisconnect.cancelled)

        StandaloneAgentHost.disconnectPeripheral()
        assertTrue("主动断开必须取消待执行的后台重连任务", pendingBeforeManualDisconnect.cancelled)
        assertTrue(AutoRecoveryPreferences.isPeripheralManuallyDisconnected(app))

        val countAfterDisconnect = queue.size
        StandaloneAgentHost.triggerAutoReconnectIfEligible(app, reason = "resume_after_manual_disconnect")
        assertEquals("主动断开后未经重新连接不得擅自后台重连", countAfterDisconnect, queue.size)
    }

    @Test
    fun `bluetooth state on triggers auto reconnect while non state on does not`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        AutoRecoveryPreferences.markPeripheralConnected(app)

        data class ScheduledTask(val delayMs: Long, var cancelled: Boolean = false, val task: () -> Unit)
        val queue = java.util.concurrent.CopyOnWriteArrayList<ScheduledTask>()
        var attempts = 0
        StandaloneAgentHost.bondedPeripheralChecker = { true }
        StandaloneAgentHost.autoReconnectScheduler = { delayMs, task ->
            val entry = ScheduledTask(delayMs = delayMs, task = task)
            queue += entry
            ({ entry.cancelled = true })
        }
        StandaloneAgentHost.autoReconnectConnector = { _ ->
            attempts += 1
            PeripheralStatusSnapshot(connected = true, hidReady = true, mode = HidMode.BLE_ABS)
        }

        bindAccessibilityService()
        queue.clear()

        listOf(BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_ON, BluetoothAdapter.STATE_TURNING_OFF)
            .forEach { state ->
                app.sendBroadcast(
                    Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
                        .putExtra(BluetoothAdapter.EXTRA_STATE, state),
                )
                shadowOf(Looper.getMainLooper()).idle()
            }
        StandaloneAgentHost.awaitReconnectExecutorForTest()
        assertEquals("非 STATE_ON 状态不得触发自动重连", 0, queue.size)

        app.sendBroadcast(
            Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_ON),
        )
        shadowOf(Looper.getMainLooper()).idle()
        StandaloneAgentHost.awaitReconnectExecutorForTest()
        assertEquals("BluetoothAdapter.STATE_ON 必须触发立即后台重连", 1, queue.size)
        assertEquals(0L, queue[0].delayMs)
        queue[0].task()
        assertEquals(1, attempts)
        assertEquals("成功后不得继续安排多余退避", 1, queue.size)
    }

    @Test
    fun `acl connected for bonded ai fei resumes reconnect after 12 backoff attempts exhausted`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        AutoRecoveryPreferences.markPeripheralConnected(app)

        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        val bondedBoard = adapter.getRemoteDevice("AA:BB:CC:DD:EE:01")
        shadowOf(bondedBoard).setName("obot-l6cLxTXx")
        shadowOf(bondedBoard).setBondState(BluetoothDevice.BOND_BONDED)
        val bondedOther = adapter.getRemoteDevice("AA:BB:CC:DD:EE:02")
        shadowOf(bondedOther).setName("Sony WH-1000XM5")
        shadowOf(bondedOther).setBondState(BluetoothDevice.BOND_BONDED)
        val unbondedBoard = adapter.getRemoteDevice("AA:BB:CC:DD:EE:03")
        shadowOf(unbondedBoard).setName("obot-00999999")
        shadowOf(adapter).setBondedDevices(setOf(bondedBoard, bondedOther))

        data class ScheduledTask(val delayMs: Long, var cancelled: Boolean = false, val task: () -> Unit)
        val queue = java.util.concurrent.CopyOnWriteArrayList<ScheduledTask>()
        var boardPoweredOn = false
        var successCount = 0
        StandaloneAgentHost.autoReconnectScheduler = { delayMs, task ->
            val entry = ScheduledTask(delayMs = delayMs, task = task)
            queue += entry
            ({ entry.cancelled = true })
        }
        StandaloneAgentHost.autoReconnectConnector = { _ ->
            if (boardPoweredOn) {
                successCount += 1
                PeripheralStatusSnapshot(connected = true, hidReady = true, mode = HidMode.BLE_ABS)
            } else {
                PeripheralStatusSnapshot(connected = false, linkSummary = "未搜到外设")
            }
        }

        bindAccessibilityService()
        var index = 0
        while (index < queue.size) {
            val entry = queue[index++]
            if (!entry.cancelled) entry.task()
        }
        assertEquals(12, queue.size)
        val exhaustedCount = queue.size

        // 12 次退避耗尽后：无关设备与未绑定设备广播均不得误唤醒。
        app.sendBroadcast(
            Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, bondedOther),
        )
        app.sendBroadcast(
            Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, unbondedBoard),
        )
        shadowOf(Looper.getMainLooper()).idle()
        StandaloneAgentHost.awaitReconnectExecutorForTest()
        assertEquals(exhaustedCount, queue.size)

        // 外设重新上电并建立 ACL 后，即便 12 次退避已耗尽仍立即恢复重连。
        boardPoweredOn = true
        app.sendBroadcast(
            Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, bondedBoard),
        )
        shadowOf(Looper.getMainLooper()).idle()
        StandaloneAgentHost.awaitReconnectExecutorForTest()
        assertEquals(exhaustedCount + 1, queue.size)
        assertEquals(0L, queue.last().delayMs)
        queue.last().task()
        assertEquals(1, successCount)
        assertEquals("ACL 唤醒并连接成功后应停止后续调度", exhaustedCount + 1, queue.size)
    }

    @Test
    fun `acl connected respects manual disconnect ota running and wired usb takeover`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        AutoRecoveryPreferences.markPeripheralConnected(app)

        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        val bondedBoard = adapter.getRemoteDevice("AA:BB:CC:DD:EE:01")
        shadowOf(bondedBoard).setName("obot-l6cLxTXx")
        shadowOf(bondedBoard).setBondState(BluetoothDevice.BOND_BONDED)
        shadowOf(adapter).setBondedDevices(setOf(bondedBoard))

        val queue = java.util.concurrent.CopyOnWriteArrayList<Pair<Long, () -> Unit>>()
        StandaloneAgentHost.autoReconnectScheduler = { delayMs, task ->
            queue += delayMs to task
            ({})
        }
        StandaloneAgentHost.autoReconnectConnector = { _ ->
            PeripheralStatusSnapshot(connected = true, hidReady = true, mode = HidMode.BLE_ABS)
        }
        bindAccessibilityService()
        queue.clear()

        // 1) 手动断开时，ACL 广播不得越权回连。
        AutoRecoveryPreferences.markPeripheralManuallyDisconnected(app)
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, bondedBoard))
        shadowOf(Looper.getMainLooper()).idle()
        StandaloneAgentHost.awaitReconnectExecutorForTest()
        assertEquals(0, queue.size)

        // 2) OTA 进行中时不得触发。
        AutoRecoveryPreferences.markPeripheralConnected(app)
        ReflectionHelpers.getField<java.util.concurrent.atomic.AtomicBoolean>(StandaloneAgentHost, "otaRunning").set(true)
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, bondedBoard))
        shadowOf(Looper.getMainLooper()).idle()
        StandaloneAgentHost.awaitReconnectExecutorForTest()
        assertEquals(0, queue.size)
        ReflectionHelpers.getField<java.util.concurrent.atomic.AtomicBoolean>(StandaloneAgentHost, "otaRunning").set(false)

        // 3) 有线 USB 接管期间不得抢开 BLE 重连。
        StandaloneAgentHost.attachWiredControl(app, com.obot.app.bridge.FakeUsbFirmwareEndpoint(token = ""))
        assertEquals(com.obot.app.bridge.ControlTransport.USB_CDC, StandaloneAgentHost.activeControlTransport())
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, bondedBoard))
        shadowOf(Looper.getMainLooper()).idle()
        StandaloneAgentHost.awaitReconnectExecutorForTest()
        assertEquals("有线 USB 在位期间 ACL 广播不得调度 BLE 重连", 0, queue.size)

        // 4) 拔除有线 USB 后再次收到已绑定外设 ACL 广播，恢复调度 BLE 重连。
        StandaloneAgentHost.bleRestoreOverride = { _ -> }
        StandaloneAgentHost.detachWiredControl(app)
        queue.clear()
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, bondedBoard))
        shadowOf(Looper.getMainLooper()).idle()
        StandaloneAgentHost.awaitReconnectExecutorForTest()
        assertEquals("USB 拔线后 ACL 广播须恢复触发重连", 1, queue.size)
    }

    @Test
    fun `acl connected skips when connectPeripheral is in flight and resumes after completion`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        AutoRecoveryPreferences.markPeripheralConnected(app)

        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        val bondedBoard = adapter.getRemoteDevice("AA:BB:CC:DD:EE:01")
        shadowOf(bondedBoard).setName("obot-l6cLxTXx")
        shadowOf(bondedBoard).setBondState(BluetoothDevice.BOND_BONDED)
        shadowOf(adapter).setBondedDevices(setOf(bondedBoard))

        val queue = java.util.concurrent.CopyOnWriteArrayList<Long>()
        StandaloneAgentHost.autoReconnectScheduler = { delayMs, _ ->
            queue += delayMs
            ({})
        }
        StandaloneAgentHost.hogpPolicy = com.obot.app.bridge.BleHogpPolicy(
            hogpPriorityYieldMs = 400L,
            pollIntervalMs = 50L,
            smpSettleBeforeMtuMs = 0L,
            splitBrainSettleWaitMs = 0L,
            aclReleaseWindowMs = 0L,
            maxSplitBrainRecoveries = 0,
        )
        StandaloneAgentHost.hidInputMountedChecker = { false }
        bindAccessibilityService()
        queue.clear()

        val inFlight = ReflectionHelpers.getField<java.util.concurrent.atomic.AtomicInteger>(StandaloneAgentHost, "connectInFlight")
        val worker = Thread { StandaloneAgentHost.connectPeripheral(app, targetAddress = "FF:EE:DD:CC:BB:AA") }
        worker.start()
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
        while (inFlight.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue("显式建连进入后 connectInFlight 必须大于 0", inFlight.get() > 0)

        // 显式建连仍在 yield/脑裂窗口时到达 ACL 广播，主线程不得阻塞且后台重连必须跳过，避免互拆。
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, bondedBoard))
        shadowOf(Looper.getMainLooper()).idle()
        StandaloneAgentHost.awaitReconnectExecutorForTest()
        assertEquals(0, queue.size)

        worker.join(3_000)
        assertEquals(0, inFlight.get())

        // 显式建连彻底结束后再收到 ACL 广播，恢复正常调度。
        AutoRecoveryPreferences.markPeripheralConnected(app)
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, bondedBoard))
        shadowOf(Looper.getMainLooper()).idle()
        StandaloneAgentHost.awaitReconnectExecutorForTest()
        assertEquals(1, queue.size)
    }

    @Test
    fun `passwordless reconnected refresh retry is not blocked by blank token guard`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        AutoRecoveryPreferences.markPeripheralConnected(app)

        val discovery = com.obot.app.bridge.BleDeviceDiscovery(app)
        val transport = com.obot.app.bridge.BleGattTransport(app)
        val session = com.obot.app.bridge.BleBridgeSession(transport, discovery) { }
        ReflectionHelpers.getField<java.util.concurrent.atomic.AtomicBoolean>(transport, "connected").set(true)
        ReflectionHelpers.setField(
            transport,
            "writeCharacteristic",
            android.bluetooth.BluetoothGattCharacteristic(
                com.obot.app.bridge.BleControlGatt.WRITE_UUID,
                android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE,
                0,
            ),
        )
        ReflectionHelpers.setField(session.client, "authenticated", true)

        StandaloneAgentHost.installTestPeripheral(
            session.client,
            snapshot = PeripheralStatusSnapshot(connected = true, hidReady = false, mode = HidMode.BLE_REL),
        )
        ReflectionHelpers.setField(StandaloneAgentHost, "lastAppContext", app)
        ReflectionHelpers.setField(StandaloneAgentHost, "session", session)

        try {
            StandaloneAgentHost.handleLinkTransition(session, "reconnected")
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                val now = StandaloneAgentHost.peripheralState.value
                if (!now.connected && now.lastError?.contains("配对 obot 设备") == true) break
                Thread.sleep(20)
            }
            val afterRetry = StandaloneAgentHost.peripheralState.value
            assertTrue(
                "免口令链路刷新未就绪须允许重连入口接管，实际=${afterRetry.lastError}",
                !afterRetry.connected && afterRetry.lastError?.contains("配对 obot 设备") == true,
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun `passwordless reconnect failed enters background backoff without blank token guard`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        AutoRecoveryPreferences.markPeripheralConnected(app)

        val discovery = com.obot.app.bridge.BleDeviceDiscovery(app)
        val transport = com.obot.app.bridge.BleGattTransport(app)
        val session = com.obot.app.bridge.BleBridgeSession(transport, discovery) { }
        val scheduledDelays = mutableListOf<Long>()
        val attemptedTokens = mutableListOf<String>()

        StandaloneAgentHost.bondedPeripheralChecker = { true }
        StandaloneAgentHost.autoReconnectScheduler = { delayMs, task ->
            scheduledDelays += delayMs
            task()
            ({})
        }
        StandaloneAgentHost.autoReconnectConnector = { _ ->
            attemptedTokens += "attempt"
            PeripheralStatusSnapshot(connected = true, hidReady = true, mode = HidMode.BLE_ABS)
        }
        ReflectionHelpers.setField(StandaloneAgentHost, "lastAppContext", app)
        ReflectionHelpers.setField(StandaloneAgentHost, "session", session)

        try {
            StandaloneAgentHost.handleLinkTransition(session, "reconnect_failed")
            assertEquals(listOf(com.obot.app.agent.BleAutoReconnectBackoff.delayForAttempt(0)), scheduledDelays)
            assertEquals(listOf("attempt"), attemptedTokens)

            // 手动断开或有线 USB 接管时，`reconnect_failed` 同样被抑制、不得进入退避。
            AutoRecoveryPreferences.markPeripheralManuallyDisconnected(app)
            ReflectionHelpers.setField(StandaloneAgentHost, "session", session)
            StandaloneAgentHost.handleLinkTransition(session, "reconnect_failed")
            assertEquals(1, scheduledDelays.size)

            AutoRecoveryPreferences.markPeripheralConnected(app)
            StandaloneAgentHost.attachWiredControl(app, com.obot.app.bridge.FakeUsbFirmwareEndpoint(token = ""))
            ReflectionHelpers.setField(StandaloneAgentHost, "session", session)
            StandaloneAgentHost.handleLinkTransition(session, "reconnect_failed")
            assertEquals(1, scheduledDelays.size)
        } finally {
            session.close()
        }
    }

    @Test
    fun `settings standby sheet exposes battery keep-alive guidance and explicit stop clears auto-standby preference`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        MainActivity.ttsProbeFactory = { _, _ -> ReadyTtsProbe() }
        bindAccessibilityService()

        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { ctrl ->
            val act = ctrl.get()
            act.openSheet(SettingsSheetKind.STANDBY_CHECKUP)
            shadowOf(Looper.getMainLooper()).idle()

            val guide = act.findViewById<TextView>(R.id.tvKeepAliveGuide)
            val batteryBtn = act.findViewById<Button>(R.id.btnBatteryUnrestricted)
            val toggleBtn = act.findViewById<Button>(R.id.btnSheetToggleStandby)

            assertTrue(guide.text.toString().contains("多任务"))
            assertTrue(batteryBtn.text.toString().contains("忽略电池优化"))

            // 在设置页开启待命 -> 记住偏好；再次点击停止 -> 清除偏好
            toggleBtn.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(AutoRecoveryPreferences.isAutoStandbyPreferred(app))

            toggleBtn.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(AutoRecoveryPreferences.isAutoStandbyPreferred(app))
        }
    }
}
