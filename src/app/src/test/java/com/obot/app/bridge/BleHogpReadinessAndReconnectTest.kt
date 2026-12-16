package com.obot.app.bridge

import com.obot.app.agent.testAgentConfig
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.obot.app.R
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.InMemorySecretStore
import com.obot.app.agent.LocalAgentRuntime
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.PeripheralStatusSnapshot
import com.obot.app.agent.canApplyReconnectedRefresh
import com.obot.app.agent.connectFailedPeripheralSnapshot
import com.obot.app.agent.disconnectedPeripheralSnapshot
import com.obot.app.agent.reconnectedPendingSnapshot
import com.obot.app.agent.RunResult
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.executor.BleAbsProbe
import com.obot.app.executor.BleAbsProbeOutcome
import com.obot.app.executor.BlePointerPolicy
import com.obot.app.executor.BlePointerPreferenceStore
import com.obot.app.executor.ExecutorAborted
import com.obot.app.executor.PointerExecutor
import com.obot.app.service.SharingState
import com.obot.app.service.StandbyMode
import com.obot.app.ui.AgentSettingsActivity
import com.obot.app.ui.ChatStreamRenderer
import com.obot.app.ui.DisabledTtsHealthProbe
import com.obot.app.ui.MainActivity
import com.obot.app.ui.QuickFixAction
import com.obot.app.ui.ReadinessCollector
import com.obot.app.ui.ReadinessDiagnostics
import com.obot.app.ui.ReadinessSeverity
import com.obot.app.ui.SettingsUiBuilder
import com.obot.app.ui.TtsHealthProbe
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class BleHogpReadinessAndReconnectTest {

    private class MutableBleTransport(
        var mode: String = "ble_rel",
        var usb: String = "asleep",
        var ble: String = "unavailable",
        var mic: String? = null,
        var boardId: String? = null,
        var transport: String? = null,
    ) : HidTransport {
        var linkState = LinkState.CONNECTED
        val sent = mutableListOf<String>()

        override fun write(line: String): String {
            if (line.startsWith("hello")) return "ok hello"
            val id = line.substringBefore(' ')
            val cmd = line.substringAfter(' ')
            sent += cmd
            return when {
                cmd == "status" ->
                    """$id ok {"mode":"$mode","usb":"$usb","ble":"$ble","ble_abs":true,"path_guard":true,"keyboard":false,"ble_paired":true,"pairing_window_open":false,"pairing_window_remaining_sec":0${mic?.let { ",\"mic\":\"$it\"" } ?: ""}${boardId?.let { ",\"board_id\":\"$it\"" } ?: ""}${transport?.let { ",\"transport\":\"$it\"" } ?: ""}}"""
                cmd == "wake_list" -> """$id ok {"active":"nihaoxiaozhi","words":["nihaoxiaozhi"]}"""
                cmd == "ota_info" -> """$id ok {"version":"0.4.2","slot":"app0","state":"valid","rollback":false}"""
                else -> "$id ok"
            }
        }

        override fun state(): LinkState = linkState
        override fun close() { linkState = LinkState.DISCONNECTED }
    }

    private class MemoryPointerPrefStore : BlePointerPreferenceStore {
        var policy: BlePointerPolicy = BlePointerPolicy.AUTO
        val probes = mutableMapOf<String, BleAbsProbeOutcome>()
        override fun loadPolicy(): BlePointerPolicy = policy
        override fun savePolicy(policy: BlePointerPolicy) { this.policy = policy }
        override fun loadDeviceProbe(deviceKey: String): BleAbsProbeOutcome =
            probes[deviceKey] ?: BleAbsProbeOutcome.UNKNOWN
        override fun saveDeviceProbe(deviceKey: String, outcome: BleAbsProbeOutcome) {
            probes[deviceKey] = outcome
        }
        override fun clearDeviceProbe(deviceKey: String) { probes.remove(deviceKey) }
        override fun clearAllDeviceProbes() { probes.clear() }
    }

    private val readyTts = object : TtsHealthProbe {
        override fun isEngineReady(): Boolean = true
        override fun isChineseOfflineAvailable(): Boolean = true
        override fun speakTestPhrase(text: String, onDone: () -> Unit, onError: (String) -> Unit) = onDone()
        override fun shutdown() = Unit
    }

    @Before
    fun setUp() {
        StandaloneAgentHost.resetForTest()
        MainActivity.secretStoreFactory = null
        MainActivity.ttsProbeFactory = { _, _ -> readyTts }
        AgentSettingsActivity.secretStoreFactory = null
    }

    @After
    fun tearDown() {
        StandaloneAgentHost.resetForTest()
        MainActivity.secretStoreFactory = null
        MainActivity.ttsProbeFactory = null
        AgentSettingsActivity.secretStoreFactory = null
    }

    @Test
    fun `AC-0001 live status json push transitions peripheral snapshot between split-brain and ble_abs ready`() {
        val tx = MutableBleTransport(mode = "ble_rel", usb = "asleep", ble = "unavailable")
        val client = BleHidClient(tx).apply { connect() }
        val initial = StandaloneAgentHost.buildConnectedPeripheralSnapshot(client)
        StandaloneAgentHost.installTestPeripheral(client, snapshot = initial)
        assertTrue(initial.connected)
        assertFalse(initial.hidReady)
        assertFalse(initial.bleHidReady)

        StandaloneAgentHost.applyLiveStatusJson(
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"ble_paired":true,"pairing_window_open":false,"pairing_window_remaining_sec":0,"board_id":"obot-8uNeAugj"}"""
        )
        val afterReady = StandaloneAgentHost.peripheralState.value
        assertTrue(afterReady.connected)
        assertTrue(afterReady.hidReady)
        assertTrue(afterReady.bleHidReady)
        assertEquals(HidMode.BLE_ABS, afterReady.mode)
        assertEquals("obot-8uNeAugj", afterReady.boardId)

        StandaloneAgentHost.applyLiveStatusJson(
            """{"mode":"ble_rel","usb":"asleep","ble":"unavailable","ble_abs":true,"path_guard":true,"keyboard":false,"ble_paired":true}"""
        )
        val afterDrop = StandaloneAgentHost.peripheralState.value
        assertTrue(afterDrop.connected)
        assertFalse(afterDrop.hidReady)
        assertFalse(afterDrop.bleHidReady)
        // 旧固件不报 board_id 时保留已知的板号。
        assertEquals("obot-8uNeAugj", afterDrop.boardId)
    }

    @Test
    fun `build connected snapshot propagates board id from status`() {
        val tx = MutableBleTransport(mode = "ble_abs", usb = "asleep", ble = "ok", boardId = "obot-8uNeAugj")
        val client = BleHidClient(tx).apply { connect() }
        val snapshot = StandaloneAgentHost.buildConnectedPeripheralSnapshot(client)
        assertEquals("obot-8uNeAugj", snapshot.boardId)
    }

    @Test
    fun `AC-0002 split-brain peripheral shows honest amber warning across main settings checkup and blocks goal launch`() {
        val app = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.BLUETOOTH_SCAN,
        )
        val btAdapter = app.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter
        Shadows.shadowOf(btAdapter).setEnabled(true)
        val powerManager = app.getSystemService(android.os.PowerManager::class.java)
        Shadows.shadowOf(powerManager).setIgnoringBatteryOptimizations(app.packageName, true)
        val secrets = InMemorySecretStore()
        val store = LocalAgentStore(app, secrets)
        store.saveConfig(
            testAgentConfig(
                vlmBaseUrl = "https://vlm.example.com",
                vlmApiKey = "vlm-k",
                vlmModel = "vlm-1",
            )
        )
        MainActivity.secretStoreFactory = { secrets }
        AgentSettingsActivity.secretStoreFactory = { secrets }

        val tx = MutableBleTransport(mode = "ble_rel", usb = "asleep", ble = "unavailable")
        val client = BleHidClient(tx).apply { connect() }
        val splitSnap = StandaloneAgentHost.buildConnectedPeripheralSnapshot(client)
        StandaloneAgentHost.installTestPeripheral(client, snapshot = splitSnap)

        val input = ReadinessCollector.collect(
            context = app,
            serviceState = SharingState(connected = true, sharing = true, standbyMode = StandbyMode.STANDALONE),
            peripheral = splitSnap,
            config = store.loadConfig(),
            localDataError = null,
            ttsProbe = readyTts,
        )
        val report = ReadinessDiagnostics.evaluate(input)
        val linkItem = report.item("peripheral_link")!!
        assertFalse("控制已连但 HID 未就绪绝不可判为绿灯", linkItem.ready)
        assertEquals(ReadinessSeverity.WARNING, linkItem.severity)
        assertEquals(QuickFixAction.RECONNECT_PERIPHERAL, linkItem.fixAction)

        val main = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertEquals("输入未就绪", main.findViewById<TextView>(R.id.tvEspBadgeText).text.toString())
        val alertStack = main.findViewById<LinearLayout>(R.id.llAlertStack)
        val alertRow = alertStack.findViewWithTag<LinearLayout>(ChatStreamRenderer.TAG_ALERT_ROW_PREFIX + "peripheral_link")
        assertTrue("主页告警栏必须显式提示输入通道未就绪", alertRow != null)
        val fixBtn = alertStack.findViewWithTag<TextView>(ChatStreamRenderer.TAG_ALERT_FIX_PREFIX + "peripheral_link")
        assertEquals("恢复输入", fixBtn?.text?.toString())

        val settings = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().get()
        val espRow = settings.findViewById<LinearLayout>(R.id.llGroupPeripheral)
            .findViewWithTag<LinearLayout>(SettingsUiBuilder.TAG_ROW_ESP_CONN)
        fun collectTexts(v: android.view.View): List<String> = when (v) {
            is TextView -> listOf(v.text.toString())
            is android.view.ViewGroup -> (0 until v.childCount).flatMap { collectTexts(v.getChildAt(it)) }
            else -> emptyList()
        }
        val espSummaryText = collectTexts(espRow).joinToString(" | ")
        assertTrue("设置页连接状态必须提示输入未就绪，实际=$espSummaryText", espSummaryText.contains("输入未就绪"))
        assertTrue(settings.findViewById<TextView>(R.id.tvPeripheralStatus).text.toString().contains("输入未就绪"))

        settings.findViewById<Button>(R.id.btnOpenSystemBluetooth).performClick()
        val nextIntent: Intent? = Shadows.shadowOf(settings).nextStartedActivity
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, nextIntent?.action)

        var runnerCalled = false
        val statuses = mutableListOf<String>()
        val result = StandaloneAgentHost.runManagedGoal(
            appContext = app,
            goal = "打开设置",
            store = store,
            onStatus = { statuses += it },
            notifyVoiceFollowUp = false,
            runner = { _, _, _, _, _, _, _ ->
                runnerCalled = true
                RunResult(LocalAgentRuntime.STATUS_FINISHED, 1)
            },
        )
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_EXECUTION, result.status)
        assertFalse("HID 未就绪时绝不可进入多模态推理循环", runnerCalled)
        assertTrue(result.blockedReason.contains("输入通道未就绪"))
    }

    @Test
    fun `AC-0003 PointerExecutor aborts without poisoning BleAbsProbeOutcome UNSUPPORTED when ble hid is unavailable`() {
        val tx = MutableBleTransport(mode = "ble_rel", usb = "asleep", ble = "unavailable")
        val client = BleHidClient(tx).apply { connect() }
        val prefs = MemoryPointerPrefStore()
        var probeCalls = 0
        val probe = BleAbsProbe {
            probeCalls += 1
            false
        }
        val executor = PointerExecutor(
            client = client,
            sleeper = {},
            preferenceStore = prefs,
            deviceKey = "meizu:84:c7:bb:5b:12:49",
            bleAbsProbe = probe,
            systemBleHidReadyProvider = { true },
        )

        try {
            executor.tap(500, 500)
            fail("ble=unavailable 时 PointerExecutor 必须拒绝执行")
        } catch (e: ExecutorAborted) {
            assertTrue(e.message?.contains("未就绪") == true)
        }
        assertEquals("HID 未就绪时不得运行 BLE_ABS 探测", 0, probeCalls)
        assertEquals(BleAbsProbeOutcome.UNKNOWN, prefs.loadDeviceProbe("meizu:84:c7:bb:5b:12:49"))

        // 模拟探测中途 HOGP 掉线：同样绝不可误写入 UNSUPPORTED
        tx.ble = "ok"
        tx.mode = "ble_abs"
        val midDropProbe = BleAbsProbe {
            tx.ble = "unavailable"
            tx.mode = "ble_rel"
            false
        }
        val midDropExec = PointerExecutor(
            client = client,
            sleeper = {},
            preferenceStore = prefs,
            deviceKey = "meizu:84:c7:bb:5b:12:49",
            bleAbsProbe = midDropProbe,
            systemBleHidReadyProvider = { true },
        )
        try {
            midDropExec.tap(500, 500)
            fail("探测中途蓝牙输入掉线应中止，不可落盘 UNSUPPORTED")
        } catch (_: ExecutorAborted) {
        }
        assertNotEquals(BleAbsProbeOutcome.UNSUPPORTED, prefs.loadDeviceProbe("meizu:84:c7:bb:5b:12:49"))

        // HOGP 恢复后，直接恢复 BLE_ABS 并缓存 SUPPORTED
        tx.ble = "ok"
        tx.mode = "ble_abs"
        val healthyExec = PointerExecutor(
            client = client,
            sleeper = {},
            preferenceStore = prefs,
            deviceKey = "meizu:84:c7:bb:5b:12:49",
            bleAbsProbe = BleAbsProbe { true },
            systemBleHidReadyProvider = { true },
        )
        tx.sent.clear()
        healthyExec.tap(500, 250)
        assertTrue(tx.sent.any { it == "in_mode ble_abs tap 16384 8192" })
        assertEquals(BleAbsProbeOutcome.SUPPORTED, prefs.loadDeviceProbe("meizu:84:c7:bb:5b:12:49"))
    }

    @Test
    fun `AC-0004 BleHogpCoordinator yields for HOGP, recovers split-brain via ACL release, and stops after bounded retries`() {
        var sleptTotal = 0L
        var inputMounted = false
        var nudgeCount = 0
        val coordinator = BleHogpCoordinator(
            policy = BleHogpPolicy(
                hogpPriorityYieldMs = 400L,
                pollIntervalMs = 100L,
                smpSettleBeforeMtuMs = 300L,
                splitBrainSettleWaitMs = 200L,
                aclReleaseWindowMs = 500L,
                maxSplitBrainRecoveries = 2,
            ),
            isHidInputMounted = { inputMounted },
            nudgeHidHost = { nudgeCount += 1 },
            sleeper = { ms -> sleptTotal += ms },
        )

        // 1) 外接输入未挂载时先 nudge 系统 HID 服务并让出 HOGP 优先建连窗口；恰一次、等待满 400ms
        coordinator.yieldForSystemHogpBeforeGatt()
        assertEquals(400L, sleptTotal)
        assertEquals("未挂载退让必须恰 nudge 一次", 1, nudgeCount)

        // 1b) 已挂载时直接建连：不 nudge、不等待
        inputMounted = true
        coordinator.yieldForSystemHogpBeforeGatt()
        assertEquals(400L, sleptTotal)
        assertEquals("已挂载时不得 nudge", 1, nudgeCount)
        inputMounted = false

        // 2) 脑裂自愈：首次建连 hidReady=false，释放 ACL 期间系统挂载 HOGP，重连后恢复 hidReady=true & BLE_ABS
        var releaseCount = 0
        val recovered = coordinator.recoverSplitBrainIfNeeded(
            initial = PeripheralStatusSnapshot(connected = true, hidReady = false, bleHidReady = false, mode = HidMode.BLE_REL),
            pollCurrentSnapshot = {
                PeripheralStatusSnapshot(
                    connected = true,
                    hidReady = inputMounted,
                    bleHidReady = inputMounted,
                    mode = if (inputMounted) HidMode.BLE_ABS else HidMode.BLE_REL,
                )
            },
            releaseGattSession = {
                releaseCount += 1
                inputMounted = true
            },
            reconnectGattSession = {
                PeripheralStatusSnapshot(
                    connected = true,
                    hidReady = inputMounted,
                    bleHidReady = inputMounted,
                    mode = if (inputMounted) HidMode.BLE_ABS else HidMode.BLE_REL,
                )
            },
        )
        assertEquals(1, releaseCount)
        assertTrue(recovered.connected && recovered.hidReady)
        assertEquals(HidMode.BLE_ABS, recovered.mode)

        // 3) 若用户在系统蓝牙中关闭了「输入设备」，达到有界重试上限后停止释放并保留明确告警态
        inputMounted = false
        var failReleases = 0
        val bounded = coordinator.recoverSplitBrainIfNeeded(
            initial = PeripheralStatusSnapshot(connected = true, hidReady = false, bleHidReady = false, mode = HidMode.BLE_REL),
            pollCurrentSnapshot = {
                PeripheralStatusSnapshot(connected = true, hidReady = false, bleHidReady = false, mode = HidMode.BLE_REL)
            },
            releaseGattSession = { failReleases += 1 },
            reconnectGattSession = {
                PeripheralStatusSnapshot(connected = true, hidReady = false, bleHidReady = false, mode = HidMode.BLE_REL)
            },
        )
        assertEquals(2, failReleases)
        assertTrue("达到有界恢复上限后应保留控制连接并诚实暴露 hidReady=false", bounded.connected && !bounded.hidReady)
    }

    @Test
    fun `system InputDevice unmount while firmware still reports ble ok flips host to warning and auto-recovers`() {
        var mounted = true
        StandaloneAgentHost.hidInputMountedChecker = { mounted }
        val tx = MutableBleTransport(mode = "ble_abs", usb = "asleep", ble = "ok")
        val client = BleHidClient(tx).apply { connect() }
        val prefs = MemoryPointerPrefStore()
        val initial = StandaloneAgentHost.buildConnectedPeripheralSnapshot(client)
        StandaloneAgentHost.installTestPeripheral(client, snapshot = initial)
        assertTrue(initial.hidReady && initial.bleHidReady)

        mounted = false
        StandaloneAgentHost.refreshSystemHidReadiness()
        val split = StandaloneAgentHost.peripheralState.value
        assertTrue(split.connected)
        assertFalse(split.hidReady)
        assertFalse(split.bleHidReady)

        val exec = PointerExecutor(
            client = client,
            sleeper = {},
            preferenceStore = prefs,
            deviceKey = "meizu:84:c7:bb:5b:12:49",
            bleAbsProbe = BleAbsProbe { false },
            systemBleHidReadyProvider = { mounted },
        )
        try {
            exec.tap(500, 500)
            fail("系统 InputDevice 未挂载时必须中止，不得误落盘 UNSUPPORTED")
        } catch (_: ExecutorAborted) {
        }
        assertEquals(BleAbsProbeOutcome.UNKNOWN, prefs.loadDeviceProbe("meizu:84:c7:bb:5b:12:49"))

        mounted = true
        StandaloneAgentHost.refreshSystemHidReadiness()
        val recovered = StandaloneAgentHost.peripheralState.value
        assertTrue(recovered.connected && recovered.hidReady && recovered.bleHidReady)
        assertEquals(HidMode.BLE_ABS, recovered.mode)
    }

    @Test
    fun `connected transport stays physical across stale none status re reconnect and endpoints`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        val store = LocalAgentStore(app, secrets)
        store.saveConfig(testAgentConfig().copy(apiEnabled = true, apiPort = 8765))
        val tx = MutableBleTransport(
            mode = "ble_abs",
            usb = "asleep",
            ble = "ok",
            boardId = "obot-l6cLxTXx",
            transport = "none",
        )
        val client = BleHidClient(tx).apply { connect() }
        val snap = StandaloneAgentHost.buildConnectedPeripheralSnapshot(client)
        assertEquals(ControlTransport.BLE_GATT, snap.transport)
        assertEquals("ble_gatt", com.obot.app.api.peripheralLinkOf(snap))
        StandaloneAgentHost.installTestPeripheral(client, snapshot = snap)

        // 固件空闲 10 秒超时后的 status 推送即使携带 transport:none，也不得覆盖在连快照。
        StandaloneAgentHost.applyLiveStatusJson(
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"transport":"none","board_id":"obot-l6cLxTXx"}""",
        )
        val live = StandaloneAgentHost.peripheralState.value
        assertEquals(ControlTransport.BLE_GATT, live.transport)
        assertEquals("ble_gatt", com.obot.app.api.peripheralLinkOf(live))

        val runtime = com.obot.app.api.StandaloneOpenApiRuntime(app, store)
        val api = com.obot.app.api.OpenApiController(runtime)
        fun get(path: String) = api.handle(
            com.obot.app.api.ApiHttpRequest("GET", path, emptyMap(), emptyMap(), byteArrayOf(), "127.0.0.1"),
        ).json!!
        val health = get("/v1/health")
        assertEquals("ble_gatt", health.getString("peripheral_link"))
        assertEquals("obot-l6cLxTXx", health.getString("board_name"))
        assertEquals("obot-l6cLxTXx", health.getString("board_id"))
        val device = get("/v1/device").getJSONObject("device")
        assertEquals("ble_gatt", device.getString("peripheral_link"))
        val peripheral = get("/v1/peripheral")
        assertEquals("ble_gatt", peripheral.getString("transport"))
        assertEquals("obot-l6cLxTXx", peripheral.getString("board_id"))

        val identity = com.obot.app.api.OpenApiServiceHost.discoveryIdentity(store)
        assertNotNull(identity)
        assertEquals("ble_gatt", identity!!.link)
        assertEquals("obot-l6cLxTXx", identity.peripheral)
        val txt = com.obot.app.api.LanDiscoveryTxt.txt(identity)
        assertEquals("ble_gatt", txt[com.obot.app.api.LanDiscoveryTxt.KEY_LINK])
        assertEquals("obot-l6cLxTXx", txt[com.obot.app.api.LanDiscoveryTxt.KEY_PERIPHERAL])

        val dropped = disconnectedPeripheralSnapshot(live, "disconnected")
        assertEquals(ControlTransport.NONE, dropped.transport)
        assertEquals("none", com.obot.app.api.peripheralLinkOf(dropped))
        val pending = reconnectedPendingSnapshot(dropped)
        assertEquals(ControlTransport.BLE_GATT, pending.transport)
        assertEquals("ble_gatt", com.obot.app.api.peripheralLinkOf(pending))

        val usb = StandaloneAgentHost.buildConnectedPeripheralSnapshot(client, ControlTransport.USB_CDC)
        assertEquals(ControlTransport.USB_CDC, usb.transport)
        assertEquals("usb_cdc", com.obot.app.api.peripheralLinkOf(usb))
    }

    @Test
    fun `build connected snapshot ignores stale none transport while preserving usb kind`() {
        val tx = MutableBleTransport(mode = "ble_abs", ble = "ok", transport = "none")
        val client = BleHidClient(tx).apply { connect() }
        assertEquals(
            ControlTransport.BLE_GATT,
            StandaloneAgentHost.buildConnectedPeripheralSnapshot(client).transport,
        )
        assertEquals(
            ControlTransport.NONE,
            StandaloneAgentHost.buildConnectedPeripheralSnapshot(client, ControlTransport.NONE).transport,
        )
        tx.transport = "ble_gatt"
        assertEquals(
            ControlTransport.BLE_GATT,
            StandaloneAgentHost.buildConnectedPeripheralSnapshot(client).transport,
        )
    }

    @Test
    fun `reconnect transition resets readiness until asynchronous refresh`() {
        val stale = PeripheralStatusSnapshot(
            connected = true,
            mode = HidMode.BLE_ABS,
            hidReady = true,
            bleHidReady = true,
            transport = ControlTransport.BLE_GATT,
            lastError = null,
        )
        val pending = reconnectedPendingSnapshot(stale)
        assertTrue(pending.connected)
        assertFalse(pending.hidReady)
        assertFalse(pending.bleHidReady)
        assertNotNull(pending.lastError)

        val dropped = disconnectedPeripheralSnapshot(stale, "disconnected")
        assertFalse(dropped.connected)
        assertFalse(dropped.hidReady)
        assertFalse(dropped.bleHidReady)
        assertEquals(ControlTransport.NONE, dropped.transport)
    }

    @Test
    fun `gatt connect failure clears the previous transport instead of keeping ble_gatt`() {
        val stale = PeripheralStatusSnapshot(
            connected = true,
            hidReady = true,
            bleHidReady = true,
            transport = ControlTransport.BLE_GATT,
        )

        val failed = connectFailedPeripheralSnapshot(stale, "外设连接失败：timeout")

        assertFalse(failed.connected)
        assertFalse(failed.hidReady)
        assertFalse(failed.bleHidReady)
        assertEquals(ControlTransport.NONE, failed.transport)
        assertEquals("未连接到外设", failed.linkSummary)
        assertEquals("外设连接失败：timeout", failed.lastError)
    }

    @Test
    fun `reconnected refresh requires current session and live link`() {
        assertFalse(canApplyReconnectedRefresh(sessionMatches = true, linkConnected = false))
        assertFalse(canApplyReconnectedRefresh(sessionMatches = false, linkConnected = true))
        assertTrue(canApplyReconnectedRefresh(sessionMatches = true, linkConnected = true))
    }


    @Test
    fun `mic capability is reported in snapshot and only trusted firmware status updates it`() {
        val tx = MutableBleTransport(mode = "ble_abs", usb = "asleep", ble = "ok", mic = "absent")
        val client = BleHidClient(tx).apply { connect() }
        val snap = StandaloneAgentHost.buildConnectedPeripheralSnapshot(client)
        assertEquals(HidMicState.ABSENT, snap.micState)
        StandaloneAgentHost.installTestPeripheral(client, snapshot = snap)

        StandaloneAgentHost.applyLiveStatusJson(
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"mic":"ready"}"""
        )
        assertEquals(HidMicState.READY, StandaloneAgentHost.peripheralState.value.micState)
        StandaloneAgentHost.applyLiveStatusJson(
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"mic":"absent"}"""
        )
        assertEquals(HidMicState.ABSENT, StandaloneAgentHost.peripheralState.value.micState)

        // 旧固件不上报 mic 时必须回落 UNKNOWN 而不是伪造无麦故障
        StandaloneAgentHost.applyLiveStatusJson(
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false}"""
        )
        assertEquals(HidMicState.UNKNOWN, StandaloneAgentHost.peripheralState.value.micState)
    }

    @Test
    fun `status characteristic dispatches board events separately from status json`() {
        val statuses = mutableListOf<String>()
        val events = mutableListOf<PeripheralControlEvent>()
        BleGattTransport.dispatchPayload(
            raw = """{"event":"button_mic"}""",
            onStatus = { statuses += it },
            onEvent = { events += it },
        )
        BleGattTransport.dispatchPayload(
            raw = """{"event":"button_stop"}""",
            onStatus = { statuses += it },
            onEvent = { events += it },
        )
        BleGattTransport.dispatchPayload(
            raw = """{"mode":"ble_abs","mic":"absent"}""",
            onStatus = { statuses += it },
            onEvent = { events += it },
        )
        assertEquals(
            listOf(PeripheralControlEvent.BUTTON_MIC_REQUEST, PeripheralControlEvent.BUTTON_STOP),
            events,
        )
        assertEquals(listOf("""{"mode":"ble_abs","mic":"absent"}"""), statuses)
    }

    @Test
    fun `NOTIFY_UUID characteristic change dispatches through real transport callback into host live status`() {
        val app = RuntimeEnvironment.getApplication()
        val tx = MutableBleTransport(mode = "ble_rel", usb = "asleep", ble = "unavailable")
        val client = BleHidClient(tx).apply { connect() }
        val initial = StandaloneAgentHost.buildConnectedPeripheralSnapshot(client)
        StandaloneAgentHost.installTestPeripheral(client, snapshot = initial)
        assertFalse(initial.hidReady)

        val transport = BleGattTransport(app)
        val dispatched = mutableListOf<String>()
        val handler = StandaloneAgentHost.statusJsonHandler(transport)
        transport.onStatusJson = { raw ->
            dispatched += raw
            handler(raw)
        }
        ReflectionHelpers.setField(StandaloneAgentHost, "transport", transport)
        StandaloneAgentHost.hidInputMountedChecker = { true }
        val device = app.getSystemService(BluetoothManager::class.java).adapter
            .getRemoteDevice("AA:BB:CC:DD:EE:FF")
        val gatt = ShadowBluetoothGatt.newInstance(device)
        ReflectionHelpers.setField(transport, "gatt", gatt)
        val callback = ReflectionHelpers.getField<BluetoothGattCallback>(transport, "callback")
        val notifyChar = BluetoothGattCharacteristic(
            BleControlGatt.NOTIFY_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            0,
        )

        val readyJson =
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"ble_paired":true,"pairing_window_open":false,"pairing_window_remaining_sec":0}"""
        notifyChar.setValue(readyJson.toByteArray(Charsets.UTF_8))
        callback.onCharacteristicChanged(gatt, notifyChar)
        assertEquals(listOf(readyJson), dispatched)
        val afterReady = StandaloneAgentHost.peripheralState.value
        assertTrue("NOTIFY 分发必须更新 host 实时状态至就绪", afterReady.hidReady && afterReady.bleHidReady)
        assertEquals(HidMode.BLE_ABS, afterReady.mode)

        val dropJson =
            """{"mode":"ble_rel","usb":"asleep","ble":"unavailable","ble_abs":true,"path_guard":true,"keyboard":false,"ble_paired":true}"""
        val foreignGatt = ShadowBluetoothGatt.newInstance(device)
        notifyChar.setValue(dropJson.toByteArray(Charsets.UTF_8))
        callback.onCharacteristicChanged(foreignGatt, notifyChar)
        assertTrue("非当前 GATT 的通知必须忽略", StandaloneAgentHost.peripheralState.value.hidReady)

        val otaChar = BluetoothGattCharacteristic(
            BleOtaGatt.NOTIFY_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            0,
        )
        otaChar.setValue(dropJson.toByteArray(Charsets.UTF_8))
        callback.onCharacteristicChanged(gatt, otaChar)
        assertTrue("OTA NOTIFY 不得触发状态分发", StandaloneAgentHost.peripheralState.value.hidReady)
        assertEquals(listOf(readyJson), dispatched)

        val staleTransport = BleGattTransport(app)
        StandaloneAgentHost.statusJsonHandler(staleTransport)(dropJson)
        assertTrue(
            "过期 transport 的状态通知必须被 host 身份守卫拦截",
            StandaloneAgentHost.peripheralState.value.hidReady,
        )
    }

    @Test
    @Config(sdk = [33])
    fun `API33 characteristic changed overload dispatches NOTIFY status into host`() {
        val app = RuntimeEnvironment.getApplication()
        val tx = MutableBleTransport(mode = "ble_rel", usb = "asleep", ble = "unavailable")
        val client = BleHidClient(tx).apply { connect() }
        StandaloneAgentHost.installTestPeripheral(
            client,
            snapshot = StandaloneAgentHost.buildConnectedPeripheralSnapshot(client),
        )
        assertFalse(StandaloneAgentHost.peripheralState.value.hidReady)

        val transport = BleGattTransport(app)
        transport.onStatusJson = StandaloneAgentHost.statusJsonHandler(transport)
        ReflectionHelpers.setField(StandaloneAgentHost, "transport", transport)
        StandaloneAgentHost.hidInputMountedChecker = { true }
        StandaloneAgentHost.hidInputMountedChecker = { true }
        val device = app.getSystemService(BluetoothManager::class.java).adapter
            .getRemoteDevice("AA:BB:CC:DD:EE:FF")
        val gatt = ShadowBluetoothGatt.newInstance(device)
        ReflectionHelpers.setField(transport, "gatt", gatt)
        val callback = ReflectionHelpers.getField<BluetoothGattCallback>(transport, "callback")
        val notifyChar = BluetoothGattCharacteristic(
            BleControlGatt.NOTIFY_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            0,
        )
        val readyJson =
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"ble_paired":true,"pairing_window_open":false,"pairing_window_remaining_sec":0}"""
        callback.onCharacteristicChanged(gatt, notifyChar, readyJson.toByteArray(Charsets.UTF_8))
        val after = StandaloneAgentHost.peripheralState.value
        assertTrue("API33 新签名分发必须更新 host 实时状态", after.hidReady && after.bleHidReady)
    }

    @Test
    fun `status notify subscription writes CCCD on the NOTIFY_UUID characteristic`() {
        val app = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        val device = app.getSystemService(BluetoothManager::class.java).adapter
            .getRemoteDevice("AA:BB:CC:DD:EE:FF")
        val probeTransport = BleGattTransport(app)
        val probeCallback = ReflectionHelpers.getField<BluetoothGattCallback>(probeTransport, "callback")
        val gatt = ShadowBluetoothGatt.newInstance(device)
        Shadows.shadowOf(gatt).setGattCallback(probeCallback)
        val service = BluetoothGattService(
            BleControlGatt.SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )
        val notifyChar = BluetoothGattCharacteristic(
            BleControlGatt.NOTIFY_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            0,
        )
        val notifyCccd = BluetoothGattDescriptor(
            BleControlGatt.CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
        )
        notifyChar.addDescriptor(notifyCccd)
        val writeChar = BluetoothGattCharacteristic(
            BleControlGatt.WRITE_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            0,
        )
        val writeCccd = BluetoothGattDescriptor(
            BleControlGatt.CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
        )
        writeChar.addDescriptor(writeCccd)
        service.addCharacteristic(writeChar)
        service.addCharacteristic(notifyChar)
        Shadows.shadowOf(gatt).addDiscoverableService(service)
        gatt.discoverServices()
        Shadows.shadowOf(gatt).allowCharacteristicNotification(notifyChar)

        val transport = probeTransport
        ReflectionHelpers.setField(transport, "gatt", gatt)
        // 经生产触发点：WRITE_UUID 的 CCCD 描述符写入成功后，transport 自动订阅状态通知。
        probeCallback.onDescriptorWrite(gatt, writeCccd, BluetoothGatt.GATT_SUCCESS)
        assertTrue(
            "触发后写入特征应被记录",
            ReflectionHelpers.getField<BluetoothGattCharacteristic>(transport, "writeCharacteristic") === writeChar,
        )
        assertTrue(
            "NOTIFY_UUID CCCD 应写入 ENABLE_NOTIFICATION_VALUE，实际=${notifyCccd.value?.toList()}",
            notifyCccd.value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE),
        )
        assertTrue(
            "订阅链完成后 transport 应进入已连接态",
            ReflectionHelpers.getField<java.util.concurrent.atomic.AtomicBoolean>(transport, "connected").get(),
        )
    }

    @Test
    fun `smpSettleDelayMs follows system hid mount state and bounded recovery nudges once per attempt`() {
        var mounted = false
        var nudges = 0
        val coordinator = BleHogpCoordinator(
            policy = BleHogpPolicy(
                hogpPriorityYieldMs = 0L,
                pollIntervalMs = 10L,
                smpSettleBeforeMtuMs = 350L,
                splitBrainSettleWaitMs = 0L,
                aclReleaseWindowMs = 100L,
                maxSplitBrainRecoveries = 2,
            ),
            isHidInputMounted = { mounted },
            nudgeHidHost = { nudges += 1 },
            sleeper = {},
        )
        assertEquals("未挂载时 MTU 请求前应等待 SMP 落定窗口", 350L, coordinator.smpSettleDelayMs())
        mounted = true
        assertEquals("已挂载时不等待", 0L, coordinator.smpSettleDelayMs())
        mounted = false

        val split = PeripheralStatusSnapshot(
            connected = true,
            hidReady = false,
            bleHidReady = false,
            mode = HidMode.BLE_REL,
        )
        val result = coordinator.recoverSplitBrainIfNeeded(
            initial = split,
            pollCurrentSnapshot = { split },
            releaseGattSession = {},
            reconnectGattSession = { split },
        )
        assertEquals("每次有界恢复尝试恰 nudge 一次系统 HID 服务", 2, nudges)
        assertFalse(result.hidReady)
    }

    @Test
    fun `split-brain dots render amber on main and settings and BLE ready hides alert with emerald dot`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        val store = LocalAgentStore(app, secrets)
        store.saveConfig(
            testAgentConfig(
                vlmBaseUrl = "https://vlm.example.com",
                vlmApiKey = "vlm-k",
                vlmModel = "vlm-1",
            )
        )
        MainActivity.secretStoreFactory = { secrets }
        AgentSettingsActivity.secretStoreFactory = { secrets }
        val amber = ContextCompat.getColor(app, R.color.amber_accent)
        val emerald = ContextCompat.getColor(app, R.color.brand_emerald)

        fun dotColorOf(view: View): Int =
            (view.background as GradientDrawable).color!!.defaultColor

        fun collectGradientColors(view: View): List<Int> {
            val own = (view.background as? GradientDrawable)?.color?.defaultColor
            val children = if (view is android.view.ViewGroup) {
                (0 until view.childCount).flatMap { collectGradientColors(view.getChildAt(it)) }
            } else {
                emptyList()
            }
            return listOfNotNull(own) + children
        }

        val splitTx = MutableBleTransport(mode = "ble_rel", usb = "asleep", ble = "unavailable")
        val splitClient = BleHidClient(splitTx).apply { connect() }
        StandaloneAgentHost.installTestPeripheral(
            splitClient,
            snapshot = StandaloneAgentHost.buildConnectedPeripheralSnapshot(splitClient),
        )
        val splitMain = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertEquals(
            "分裂态主页顶栏圆点必须为琥珀而非绿色",
            amber,
            dotColorOf(splitMain.findViewById<View>(R.id.viewEspDot)),
        )
        val splitSettings = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().get()
        val splitRow = splitSettings.findViewById<LinearLayout>(R.id.llGroupPeripheral)
            .findViewWithTag<LinearLayout>(SettingsUiBuilder.TAG_ROW_ESP_CONN)
        val splitColors = collectGradientColors(splitRow)
        assertTrue("分裂态设置页连接行必须含琥珀圆点，实际=$splitColors", splitColors.contains(amber))
        assertFalse("分裂态设置页连接行不得出现绿色圆点", splitColors.contains(emerald))

        StandaloneAgentHost.hidInputMountedChecker = { true }
        Shadows.shadowOf(app).grantPermissions(
            android.Manifest.permission.RECORD_AUDIO,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.BLUETOOTH_SCAN,
        )
        val btAdapter = app.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter
        Shadows.shadowOf(btAdapter).setEnabled(true)
        val powerManager = app.getSystemService(android.os.PowerManager::class.java)
        Shadows.shadowOf(powerManager).setIgnoringBatteryOptimizations(app.packageName, true)
        val service = Robolectric.buildService(
            com.obot.app.service.ObotAccessibilityService::class.java,
        ).create().get()
        ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
        service.startStandaloneStandby()
        try {
            val readyTx = MutableBleTransport(mode = "ble_abs", usb = "asleep", ble = "ok")
            val readyClient = BleHidClient(readyTx).apply { connect() }
            val readySnap = StandaloneAgentHost.buildConnectedPeripheralSnapshot(readyClient)
            assertTrue(readySnap.hidReady && readySnap.bleHidReady)
            StandaloneAgentHost.installTestPeripheral(readyClient, snapshot = readySnap)
            val readyMain = Robolectric.buildActivity(MainActivity::class.java).setup().get()
            assertEquals(
                "BLE 就绪后主页圆点应为绿色",
                emerald,
                dotColorOf(readyMain.findViewById<View>(R.id.viewEspDot)),
            )
            val alertStack = readyMain.findViewById<LinearLayout>(R.id.llAlertStack)
            val alertRow = alertStack.findViewWithTag<LinearLayout>(
                ChatStreamRenderer.TAG_ALERT_ROW_PREFIX + "peripheral_link"
            )
            assertEquals("BLE 路径就绪后外设告警行必须隐藏", null, alertRow)
            assertEquals(View.GONE, alertStack.visibility)
        } finally {
            com.obot.app.service.ObotAccessibilityService.instance?.stopSharing()
        }
    }
}
