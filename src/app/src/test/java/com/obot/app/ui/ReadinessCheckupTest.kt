package com.obot.app.ui

import com.obot.app.agent.testAgentConfig
import android.Manifest
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.obot.app.R
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.InMemorySecretStore
import com.obot.app.agent.VoiceSourceMode
import com.obot.app.bridge.HidMicState
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.PeripheralStatusSnapshot
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.bridge.BleHidClient
import com.obot.app.bridge.HidMode
import com.obot.app.bridge.HidTransport
import com.obot.app.bridge.LinkState
import com.obot.app.service.ObotAccessibilityService
import com.obot.app.service.AutoRecoveryPreferences
import com.obot.app.agent.LocalAgentRuntime
import com.obot.app.agent.RunResult
import com.obot.app.bridge.BleVoiceGatt
import com.obot.app.voice.OfflineTtsEngine
import com.obot.app.voice.StandaloneVoiceRuntime
import com.obot.app.voice.TtsEngine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.shadows.ShadowTextToSpeech
import org.robolectric.util.ReflectionHelpers

/**
 * 原主页常驻四灯仪表盘已升级为「无事隐身、有事置顶」的轻量异常提示栈（llAlertStack）与设置页全面体检弹窗；
 * 保留全部纯就绪诊断测试、TTS 探测器生命周期测试与设置焦点跳转测试，并验证主页异常栈的隐身与一键修复行为。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class ReadinessCheckupTest {
    private var service: ServiceController<ObotAccessibilityService>? = null

    private class FakeTtsProbe(
        var engineReady: Boolean = true,
        var chineseOffline: Boolean = true,
        var onSpeak: ((String) -> Unit)? = null,
    ) : TtsHealthProbe {
        val spokenTexts = mutableListOf<String>()
        override fun isEngineReady(): Boolean = engineReady
        override fun isChineseOfflineAvailable(): Boolean = engineReady && chineseOffline
        override fun speakTestPhrase(text: String, onDone: () -> Unit, onError: (String) -> Unit) {
            spokenTexts.add(text)
            onSpeak?.invoke(text)
            if (isChineseOfflineAvailable()) onDone() else onError("缺少离线中文语音包")
        }
        override fun shutdown() = Unit
    }

    private fun fullReadyInput() = ReadinessInput(
        accessibilityBound = true,
        accessibilityRegistered = true,
        hasWriteSecureSettings = false,
        notificationPermissionGranted = true,
        notificationsEnabled = true,
        bluetoothConnectGranted = true,
        hasBondedPeripheral = true,
        peripheralConnected = true,
        peripheralHidReady = true,
        peripheralSummary = "外设已连接（模式：ble_abs）",
        blePaired = true,
        pairingWindowOpen = false,
        pairingWindowRemainingSec = 0,
        ttsEngineReady = true,
        chineseOfflineTtsAvailable = true,
        offlineAsrReady = true,
        activeWakeWord = "nihaoxiaozhi",
        wakeWordsCount = 13,
        localStoreHealthy = true,
        vlmBaseUrlConfigured = true,
        vlmApiKeyConfigured = true,
        vlmModelConfigured = true,
        vlmValidationError = null,
    )

    @Test
    fun `minimal mode marks vlm and asr not applicable and stays ready`() {
        val minimal = ReadinessDiagnostics.evaluate(
            fullReadyInput().copy(
                minimalMode = true,
                vlmBaseUrlConfigured = false,
                vlmApiKeyConfigured = false,
                vlmModelConfigured = false,
                offlineAsrReady = false,
                offlineAsrError = null,
            ),
        )
        val vlmItem = minimal.item("vlm_config")!!
        assertFalse(vlmItem.applicable)
        assertTrue(vlmItem.ready)
        val asrItem = minimal.item("asr_and_wake")!!
        assertFalse(asrItem.applicable)
        assertTrue(asrItem.ready)
        assertTrue(minimal.allReady)
        assertEquals(0, minimal.abnormalCount)

        val full = ReadinessDiagnostics.evaluate(
            fullReadyInput().copy(
                vlmBaseUrlConfigured = false,
                vlmApiKeyConfigured = false,
                vlmModelConfigured = false,
                offlineAsrReady = false,
                offlineAsrError = null,
            ),
        )
        assertTrue(full.item("vlm_config")!!.applicable)
        assertFalse(full.allReady)

        // 非极简双故障（模型缺失 + 强制手机麦未授）保持既有次序：模型错误优先。
        val doubleFault = ReadinessDiagnostics.evaluate(
            fullReadyInput().copy(
                voiceSourceMode = VoiceSourceMode.PHONE,
                recordAudioGranted = false,
                offlineAsrReady = false,
                offlineAsrError = null,
            ),
        )
        val doubleFaultItem = doubleFault.item("asr_and_wake")!!
        assertEquals(ReadinessSeverity.ERROR, doubleFaultItem.severity)
        assertTrue(doubleFaultItem.reason.contains("内置离线语音模型资产未就绪"))
    }

    @Before
    fun setUp() {
        ReadinessCollector.offlineAsrStatusOverride = com.obot.app.voice.AsrAssetStatus(true)
        StandaloneAgentHost.resetForTest()
    }

    @After
    fun tearDown() {
        ReadinessCollector.offlineAsrStatusOverride = null
        MainActivity.secretStoreFactory = null
        MainActivity.ttsProbeFactory = null
        MainActivity.accessibilityRebindRunner = null
        MainActivity.peripheralReconnectRunner = null
        ShadowTextToSpeech.reset()
        ObotAccessibilityService.instance?.stopSharing()
        service?.destroy()
        StandaloneAgentHost.resetForTest()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun connectAccessibilityService() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        service = controller
        ReflectionHelpers.callInstanceMethod<Void>(controller.get(), "onServiceConnected")
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `evaluate returns four ready lights and clean whole device summary when all capabilities are ready`() {
        val report = ReadinessDiagnostics.evaluate(fullReadyInput())

        assertTrue(report.allReady)
        assertEquals(0, report.abnormalCount)
        assertEquals(4, report.lights.size)
        assertTrue(report.lights.all { it.ready })
        assertTrue(report.overallSummary.contains("整机可用"))
    }

    @Test
    fun `no saved vision profile yields an unconfigured guide and blocks launch`() {
        val report = ReadinessDiagnostics.evaluate(
            fullReadyInput().copy(
                vlmProfileCount = 0,
                vlmBaseUrlConfigured = false,
                vlmApiKeyConfigured = false,
                vlmModelConfigured = false,
                vlmValidationError = "尚未添加多模态大模型配置",
            ),
        )
        val item = report.item("vlm_config")!!
        assertFalse(item.ready)
        assertTrue(item.reason, item.reason.contains("尚未添加多模态大模型"))
        assertEquals("去添加模型", item.fixLabel)
        assertEquals("vlm_config", report.firstBlockerForLaunch()?.id)
    }

    @Test
    fun `evaluate pins abnormal items ahead of ready items and maps t050 pairing window and fixes`() {
        val report = ReadinessDiagnostics.evaluate(
            fullReadyInput().copy(
                accessibilityBound = false,
                hasWriteSecureSettings = true,
                notificationsEnabled = false,
                bluetoothConnectGranted = true,
                hasBondedPeripheral = false,
                peripheralConnected = false,
                blePaired = false,
                pairingWindowOpen = false,
                chineseOfflineTtsAvailable = false,
                offlineAsrReady = false,
                localStoreHealthy = false,
                localDataError = "加密密钥失效",
                vlmModelConfigured = false,
            )
        )

        assertFalse(report.allReady)
        assertFalse(report.lights.any { it.ready })
        // t0179 新增就绪条目：电池优化忽略、蓝牙开关、定位服务（sdk 32 不依赖定位）
        // 与蓝牙权限在该输入下全部就绪，ready 子集精确锁定为此四项。
        val readyIds = report.items.filter { it.ready }.map { it.id }
        assertEquals(
            listOf("battery_optimization", "bluetooth_switch", "bluetooth_permission", "bluetooth_location"),
            readyIds,
        )
        assertEquals(report.items.size - readyIds.size, report.items.indexOfFirst { it.ready })

        assertEquals(QuickFixAction.SELF_HEAL_ACCESSIBILITY, report.item("accessibility")?.fixAction)
        assertEquals(QuickFixAction.OPEN_NOTIFICATION_SETTINGS, report.item("notifications")?.fixAction)
        val peripheral = report.item("peripheral_link")!!
        assertEquals(QuickFixAction.OPEN_BLUETOOTH_SETTINGS, peripheral.fixAction)
        assertTrue(peripheral.reason.contains("外设未绑定"))
        assertTrue(peripheral.reason.contains("系统蓝牙配对"))
        assertEquals(QuickFixAction.OPEN_TTS_SETTINGS, report.item("offline_tts")?.fixAction)
        assertEquals(QuickFixAction.NONE, report.item("asr_and_wake")?.fixAction)
        assertEquals(QuickFixAction.RESTORE_BACKUP_IN_SETTINGS, report.item("storage")?.fixAction)
        assertEquals(QuickFixAction.RESTORE_BACKUP_IN_SETTINGS, report.item("vlm_config")?.fixAction)

        val mixedReport = ReadinessDiagnostics.evaluate(
            fullReadyInput().copy(
                accessibilityBound = false,
                vlmModelConfigured = false,
            )
        )
        val firstReadyIndex = mixedReport.items.indexOfFirst { it.ready }
        assertEquals(2, firstReadyIndex)
        assertTrue(mixedReport.items.subList(0, firstReadyIndex).none { it.ready })
        assertTrue(mixedReport.items.subList(firstReadyIndex, mixedReport.items.size).all { it.ready })

        // t0211 退役 180 秒配对窗倒计时：即使旧固件仍上报 remainingSec，诊断文案也不再拼接剩余秒数或 3 分钟超时。
        val openWindowReport = ReadinessDiagnostics.evaluate(
            fullReadyInput().copy(
                peripheralConnected = false,
                hasBondedPeripheral = false,
                blePaired = false,
                pairingWindowOpen = true,
                pairingWindowRemainingSec = 115,
            )
        )
        val openReason = openWindowReport.item("peripheral_link")!!.reason
        assertTrue("持续开窗应提示配对窗开放中，实际=$openReason", openReason.contains("配对窗开放中"))
        assertFalse("持续开窗不得展示剩余倒计时，实际=$openReason", openReason.contains("剩余"))
        assertFalse("持续开窗不得展示残余秒数 115，实际=$openReason", openReason.contains("115"))
        assertFalse("持续开窗不得提及 3 分钟超时，实际=$openReason", openReason.contains("3 分钟"))
        assertEquals(QuickFixAction.OPEN_BLUETOOTH_SETTINGS, openWindowReport.item("peripheral_link")!!.fixAction)
    }

    @Test
    fun `bluetooth off scan missing and battery not ignored produce abnormal items with fix actions`() {
        val report = ReadinessDiagnostics.evaluate(
            fullReadyInput().copy(
                bluetoothEnabled = false,
                bluetoothScanGranted = false,
                batteryOptimizationIgnored = false,
                bluetoothLocationRelevant = false,
            )
        )

        val switchItem = report.item("bluetooth_switch")!!
        assertFalse(switchItem.ready)
        assertEquals(QuickFixAction.OPEN_BLUETOOTH_SETTINGS, switchItem.fixAction)
        assertTrue(switchItem.reason.contains("蓝牙未开启"))

        val permissionItem = report.item("bluetooth_permission")!!
        assertFalse(permissionItem.ready)
        assertEquals(QuickFixAction.REQUEST_BLUETOOTH_PERMISSION, permissionItem.fixAction)
        assertTrue(permissionItem.reason.contains("扫描权限"))

        val batteryItem = report.item("battery_optimization")!!
        assertFalse(batteryItem.ready)
        assertEquals(QuickFixAction.OPEN_BATTERY_OPTIMIZATION_SETTINGS, batteryItem.fixAction)

        // 定位不相关（Android 12+ 扫描豁免）时定位条目恒就绪。
        assertTrue(report.item("bluetooth_location")!!.ready)
        assertFalse(report.light(ReadinessLightId.BLUETOOTH_PERIPHERAL).ready)
        assertFalse(report.light(ReadinessLightId.SCREEN_AND_NOTIFICATION).ready)
    }

    @Test
    fun `location relevant and services off produces abnormal bluetooth location item`() {
        val report = ReadinessDiagnostics.evaluate(
            fullReadyInput().copy(
                bluetoothLocationRelevant = true,
                bluetoothLocationServicesEnabled = false,
            )
        )

        val locationItem = report.item("bluetooth_location")!!
        assertFalse(locationItem.ready)
        assertEquals(QuickFixAction.OPEN_LOCATION_SETTINGS, locationItem.fixAction)
        assertTrue(locationItem.reason.contains("定位服务未开启"))
    }

    @Test
    fun `notifications item stays abnormal but never blocks launch`() {
        val report = ReadinessDiagnostics.evaluate(
            fullReadyInput().copy(
                notificationPermissionGranted = false,
                notificationsEnabled = false,
            )
        )

        assertFalse(report.item("notifications")!!.ready)
        assertEquals(QuickFixAction.REQUEST_NOTIFICATION_PERMISSION, report.item("notifications")?.fixAction)
        assertEquals(null, report.firstBlockerForLaunch())
    }

    @Test
    fun `quick fix actions launch battery and location settings intents`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        MainActivity.secretStoreFactory = { secrets }
        // 种子全功能配置避免极简默认重定向干扰本用例。
        LocalAgentStore(app, secrets).saveConfig(testAgentConfig(vlmBaseUrl = "", vlmApiKey = "", vlmModel = ""))
        MainActivity.ttsProbeFactory = { _, _ -> FakeTtsProbe() }

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        val batteryItem = CheckupItem(
            id = "battery_optimization",
            light = ReadinessLightId.SCREEN_AND_NOTIFICATION,
            title = "忽略电池优化（后台保活）",
            ready = false,
            severity = ReadinessSeverity.ERROR,
            reason = "尚未加入电池优化白名单",
            fixLabel = "加入白名单",
            fixAction = QuickFixAction.OPEN_BATTERY_OPTIMIZATION_SETTINGS,
        )
        activity.executeQuickFix(batteryItem)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            shadowOf(activity).nextStartedActivity?.action,
        )

        val locationItem = CheckupItem(
            id = "bluetooth_location",
            light = ReadinessLightId.BLUETOOTH_PERIPHERAL,
            title = "系统定位服务（蓝牙扫描）",
            ready = false,
            severity = ReadinessSeverity.ERROR,
            reason = "系统定位服务未开启",
            fixLabel = "去开启定位",
            fixAction = QuickFixAction.OPEN_LOCATION_SETTINGS,
        )
        activity.executeQuickFix(locationItem)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            Settings.ACTION_LOCATION_SOURCE_SETTINGS,
            shadowOf(activity).nextStartedActivity?.action,
        )
        controller.pause().stop().destroy()
    }

    @Test
    fun `main activity hides alert stack when all ready and shows one tap fix bars only when abnormal`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        MainActivity.secretStoreFactory = { secrets }
        // t0177：种子 full 配置避免极简默认重定向干扰本用例（产品新鲜默认已由配置单测钉住）
        LocalAgentStore(app, secrets).saveConfig(testAgentConfig(vlmBaseUrl = "", vlmApiKey = "", vlmModel = ""))
        MainActivity.ttsProbeFactory = { _, _ -> FakeTtsProbe(engineReady = true, chineseOffline = true) }

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()
        val alertStack = activity.findViewById<LinearLayout>(R.id.llAlertStack)

        // 异常期：显示顶部警告条，支持直达模型配置与无障碍自愈
        assertEquals(View.VISIBLE, alertStack.visibility)
        assertTrue(alertStack.childCount >= 2)

        val vlmFix = alertStack.findViewWithTag<View>(ChatStreamRenderer.TAG_ALERT_FIX_PREFIX + "vlm_config")
        assertNotNull(vlmFix)
        vlmFix.performClick()
        val settingsIntent = shadowOf(activity).nextStartedActivity
        assertEquals(AgentSettingsActivity::class.java.name, settingsIntent.component?.className)
        assertEquals(ReadinessDiagnostics.SECTION_VLM, settingsIntent.getStringExtra(AgentSettingsActivity.EXTRA_FOCUS_SECTION))

        // 补齐全部条件后：警告栈完全隐藏（无事隐身）
        connectAccessibilityService()
        shadowOf(app).grantPermissions(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
        )
        val powerManager = app.getSystemService(PowerManager::class.java)
        shadowOf(powerManager).setIgnoringBatteryOptimizations(app.packageName, true)
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        val bondedDevice = adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF")
        shadowOf(bondedDevice).setName("obot HID")
        shadowOf(adapter).setBondedDevices(setOf(bondedDevice))
        LocalAgentStore(app, secrets).saveConfig(
            testAgentConfig(
                vlmBaseUrl = "https://vlm.example.com",
                vlmApiKey = "vlm-key",
                vlmModel = "gpt-4o-mini",
            )
        )
        val client = BleHidClient(object : HidTransport {
            override fun write(line: String): String =
                if (line.startsWith("hello")) "ok hello" else "${line.substringBefore(' ')} ok"
            override fun state(): LinkState = LinkState.CONNECTED
            override fun close() = Unit
        }).apply { connect() }
        StandaloneAgentHost.installTestPeripheral(
            client = client,
            snapshot = PeripheralStatusSnapshot(
                connected = true,
                linkSummary = "外设已连接（模式：usb_abs）",
                mode = HidMode.USB_ABS,
                hidReady = true,
                wakeWords = listOf("嗨小欧"),
                activeWakeWord = "嗨小欧",
                blePaired = true,
            ),
        )
        controller.pause().resume()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("整机就绪时主界面警告条必须完全隐身", View.GONE, alertStack.visibility)
        assertEquals("USB 直连", activity.findViewById<TextView>(R.id.tvEspBadgeText).text.toString())

        // 外设断连时：警告条重新浮现并提供一键「重连」
        StandaloneAgentHost.resetForTest()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, alertStack.visibility)
        var reconnectedToken: String? = null
        MainActivity.peripheralReconnectRunner = { _ ->
            reconnectedToken = "called"
            PeripheralStatusSnapshot(connected = false, lastError = "模拟重连超时")
        }
        val reconnectBtn = alertStack.findViewWithTag<View>(ChatStreamRenderer.TAG_ALERT_FIX_PREFIX + "peripheral_link")
        assertNotNull(reconnectBtn)
        reconnectBtn.performClick()
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
        while (reconnectedToken == null && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertEquals("called", reconnectedToken)
        controller.pause().stop().destroy()
    }

    @Config(sdk = [33])
    @Test
    fun `passwordless paired detection falls back to auto reconnect preference without bluetooth permission`() {
        val app = RuntimeEnvironment.getApplication()
        MainActivity.secretStoreFactory = { InMemorySecretStore() }
        MainActivity.ttsProbeFactory = { _, _ -> FakeTtsProbe() }
        AutoRecoveryPreferences.clearForTest(app)
        StandaloneAgentHost.resetForTest()
        try {
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            val activity = controller.get()
            shadowOf(Looper.getMainLooper()).idle()
            // 未授权 BLUETOOTH_CONNECT 时无法枚举系统绑定，按「曾成功连接过外设」偏好判定。
            assertFalse(activity.hasPairedPeripheral())
            AutoRecoveryPreferences.markPeripheralConnected(app)
            assertTrue("缺权限时曾连接过外设也必须判定为已配对，发送任务才能前置申请蓝牙权限", activity.hasPairedPeripheral())
            controller.pause().stop().destroy()
        } finally {
            AutoRecoveryPreferences.clearForTest(app)
        }
    }

    @Config(sdk = [33])
    @Test
    fun `passwordless reconnect fix connects with empty token when a board is bonded`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        MainActivity.secretStoreFactory = { secrets }
        MainActivity.ttsProbeFactory = { _, _ -> FakeTtsProbe(engineReady = true, chineseOffline = true) }
        connectAccessibilityService()
        shadowOf(app).grantPermissions(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
        )
        val powerManager = app.getSystemService(PowerManager::class.java)
        shadowOf(powerManager).setIgnoringBatteryOptimizations(app.packageName, true)
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        val bondedDevice = adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF")
        shadowOf(bondedDevice).setName("obot HID")
        shadowOf(adapter).setBondedDevices(setOf(bondedDevice))
        LocalAgentStore(app, secrets).saveConfig(testAgentConfig())
        StandaloneAgentHost.resetForTest()

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()
        // 免口令会话没有任何口令可作判据，必须按系统绑定状态成立。
        assertTrue("免口令 + 已绑板必须判定为已配对外设", activity.hasPairedPeripheral())

        var reconnectedToken: String? = null
        MainActivity.peripheralReconnectRunner = { _ ->
            reconnectedToken = "called"
            PeripheralStatusSnapshot(connected = false, lastError = "模拟重连超时")
        }
        val alertStack = activity.findViewById<LinearLayout>(R.id.llAlertStack)
        val reconnectBtn = alertStack.findViewWithTag<View>(ChatStreamRenderer.TAG_ALERT_FIX_PREFIX + "peripheral_link")
        assertNotNull(reconnectBtn)
        reconnectBtn.performClick()
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
        while (reconnectedToken == null && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertEquals("免口令也必须发起重连，而不是跳到设置页", "called", reconnectedToken)
        controller.pause().stop().destroy()
    }

    @Config(sdk = [33])
    @Test
    fun `sdk 33 notification alert fix handles permanent denial fallback and self heal retry limit`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        MainActivity.secretStoreFactory = { secrets }
        LocalAgentStore(app, secrets).saveConfig(testAgentConfig(vlmBaseUrl = "", vlmApiKey = "", vlmModel = ""))
        MainActivity.ttsProbeFactory = { _, _ -> FakeTtsProbe() }
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()
        val alertStack = activity.findViewById<LinearLayout>(R.id.llAlertStack)

        // 自愈重试耗尽时引导前往系统无障碍设置
        val prefs = activity.getSharedPreferences("obot_recovery", Context.MODE_PRIVATE)
        prefs.edit().putInt("self_heal_attempts", 5).putLong("self_heal_last_ms", SystemClock.elapsedRealtime()).apply()
        val a11yFix = alertStack.findViewWithTag<View>(ChatStreamRenderer.TAG_ALERT_FIX_PREFIX + "accessibility")
        assertNotNull(a11yFix)
        a11yFix.performClick()
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, shadowOf(activity).nextStartedActivity.action)

        // 连接无障碍后，通知缺失上升为当前看屏分组首要修复项
        connectAccessibilityService()
        shadowOf(Looper.getMainLooper()).idle()
        val allowNotifBtn = alertStack.findViewWithTag<View>(ChatStreamRenderer.TAG_ALERT_FIX_PREFIX + "notifications")
        assertNotNull(allowNotifBtn)
        allowNotifBtn.performClick()
        val permLaunch = shadowOf(activity).nextStartedActivityForResult
        assertNotNull(permLaunch)
        shadowOf(activity).clearNextStartedActivities()
        shadowOf(app.packageManager).setShouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS, false)
        shadowOf(activity).receiveResult(
            permLaunch.intent,
            android.app.Activity.RESULT_OK,
            Intent()
                .putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES", arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                .putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_RESULTS", intArrayOf(PackageManager.PERMISSION_DENIED)),
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, shadowOf(activity).nextStartedActivity.action)

        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(nm).setNotificationsEnabled(false)
        controller.pause().resume()
        shadowOf(Looper.getMainLooper()).idle()
        alertStack.findViewWithTag<View>(ChatStreamRenderer.TAG_ALERT_FIX_PREFIX + "notifications").performClick()
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, shadowOf(activity).nextStartedActivity.action)

        controller.pause().stop().destroy()
    }

    @Test
    fun `launchWithFallback recovers gracefully when primary settings activity is unavailable`() {
        val launched = mutableListOf<String>()
        val probeActivity = object : android.app.Activity() {
            override fun startActivity(intent: Intent) {
                if (intent.action == "com.android.settings.TTS_SETTINGS") {
                    throw android.content.ActivityNotFoundException("missing oem page")
                }
                launched.add(intent.action ?: "")
            }
        }
        val hint = ReadinessNavigator.launchWithFallback(
            probeActivity,
            ReadinessNavigator.buildTtsSettingsIntents("com.obot.app"),
            "已退回备选设置页",
        )
        assertEquals("已退回备选设置页", hint)
        assertEquals(listOf(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA), launched)
    }

    @Test
    fun `offline asr asset failure isolates into voice check and preserves model light readiness`() {
        val app = RuntimeEnvironment.getApplication()
        val config = testAgentConfig(
            vlmBaseUrl = "https://vlm.example.com",
            vlmApiKey = "vlm-k",
            vlmModel = "gpt-4o",
        )
        val input = ReadinessCollector.collect(
            context = app,
            serviceState = ObotAccessibilityService.state.value,
            peripheral = StandaloneAgentHost.peripheralState.value,
            config = config,
            localDataError = null,
            ttsProbe = FakeTtsProbe(engineReady = true, chineseOffline = true),
            offlineAsrStatus = com.obot.app.voice.AsrAssetStatus(false, "内置离线语音模型资产缺失：asr/model.int8.onnx"),
        )
        val report = ReadinessDiagnostics.evaluate(input)
        assertTrue(report.light(ReadinessLightId.MODEL_API).ready)
        assertTrue(report.item("vlm_config")?.ready == true)
        assertTrue(
            "就绪摘要应呈现 provider 与模型，实际=${report.item("vlm_config")?.reason}",
            report.item("vlm_config")!!.reason.contains("自定义 OpenAI 兼容接口") &&
                report.item("vlm_config")!!.reason.contains("gpt-4o"),
        )
        val voiceItem = report.item("asr_and_wake")!!
        assertFalse(voiceItem.ready)
        assertEquals(ReadinessLightId.VOICE_WAKE_AND_TTS, voiceItem.light)
        assertTrue(voiceItem.reason.contains("内置离线语音模型"))
        assertFalse(report.light(ReadinessLightId.VOICE_WAKE_AND_TTS).ready)
    }

    @Test
    fun `collector wires minimal mode into diagnostics and api readiness`() {
        val input = ReadinessCollector.collect(
            context = RuntimeEnvironment.getApplication(),
            serviceState = ObotAccessibilityService.state.value,
            peripheral = StandaloneAgentHost.peripheralState.value,
            config = AgentConfig(minimalMode = true),
            localDataError = null,
            ttsProbe = FakeTtsProbe(engineReady = true, chineseOffline = true),
            offlineAsrStatus = com.obot.app.voice.AsrAssetStatus(false),
        )
        assertTrue("Collector 须从生效配置填充 minimalMode", input.minimalMode)
        val report = ReadinessDiagnostics.evaluate(input)
        val vlmItem = report.item("vlm_config")!!
        assertFalse(vlmItem.applicable)
        assertTrue(vlmItem.ready)
        val asrItem = report.item("asr_and_wake")!!
        assertFalse(asrItem.applicable)
        assertTrue(asrItem.ready)
        val json = com.obot.app.api.ApiReadiness.toJson(report)
        assertFalse(json.getBoolean("vlm_applicable"))
        assertEquals(report.abnormalCount, json.getInt("abnormal_count"))
    }

    @Test
    fun `minimal mode keeps phone mic denial and peripheral only warnings`() {
        val phoneDenied = ReadinessDiagnostics.evaluate(
            fullReadyInput().copy(
                minimalMode = true,
                voiceSourceMode = VoiceSourceMode.PHONE,
                recordAudioGranted = false,
                offlineAsrReady = false,
                offlineAsrError = null,
            ),
        )
        val deniedItem = phoneDenied.item("asr_and_wake")!!
        assertTrue(deniedItem.applicable)
        assertFalse(deniedItem.ready)
        assertTrue(deniedItem.reason.contains("录音权限"))
        assertEquals(QuickFixAction.REQUEST_RECORD_PERMISSION, deniedItem.fixAction)

        val peripheralOnly = ReadinessDiagnostics.evaluate(
            fullReadyInput().copy(
                minimalMode = true,
                voiceSourceMode = VoiceSourceMode.PERIPHERAL,
                peripheralMicState = HidMicState.ABSENT,
                offlineAsrReady = false,
                offlineAsrError = null,
            ),
        )
        val onlyItem = peripheralOnly.item("asr_and_wake")!!
        assertTrue(onlyItem.applicable)
        assertFalse(onlyItem.ready)
        assertTrue(onlyItem.reason.contains("强制外设麦不可用"))
    }

    @Test
    fun `collector binds an empty profile list to the unconfigured model guide`() {
        val input = ReadinessCollector.collect(
            context = RuntimeEnvironment.getApplication(),
            serviceState = ObotAccessibilityService.state.value,
            peripheral = StandaloneAgentHost.peripheralState.value,
            config = AgentConfig(minimalMode = false),
            localDataError = null,
            ttsProbe = FakeTtsProbe(engineReady = true, chineseOffline = true),
            offlineAsrStatus = com.obot.app.voice.AsrAssetStatus(true),
        )
        val report = ReadinessDiagnostics.evaluate(input)

        assertFalse(report.light(ReadinessLightId.MODEL_API).ready)
        val item = report.item("vlm_config")!!
        assertFalse(item.ready)
        assertTrue(item.reason.contains("尚未添加多模态大模型"))
    }

    @Test
    fun `agent settings opens matching bottom sheet and focuses requested target input when opened with extra`() {
        val app = RuntimeEnvironment.getApplication()
        val vlmIntent = Intent(app, AgentSettingsActivity::class.java).putExtra(
            AgentSettingsActivity.EXTRA_FOCUS_SECTION,
            ReadinessDiagnostics.SECTION_VLM,
        )
        val vlmController = Robolectric.buildActivity(AgentSettingsActivity::class.java, vlmIntent).setup()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, vlmController.get().findViewById<View>(R.id.panelModelKeys).visibility)
        assertTrue(vlmController.get().findViewById<EditText>(R.id.etVlmBase).isFocused)
        vlmController.pause().stop().destroy()

        val btIntent = Intent(app, AgentSettingsActivity::class.java).putExtra(
            AgentSettingsActivity.EXTRA_FOCUS_SECTION,
            ReadinessDiagnostics.SECTION_PERIPHERAL,
        )
        val btController = Robolectric.buildActivity(AgentSettingsActivity::class.java, btIntent).setup()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, btController.get().findViewById<View>(R.id.panelEspConn).visibility)
        assertTrue(btController.get().findViewById<android.widget.Button>(R.id.btnOpenSystemBluetooth).isFocused)
        btController.pause().stop().destroy()
    }

    @Test
    fun `android tts probe forwards speak callbacks on main thread and suppresses late callbacks after shutdown`() {
        val app = RuntimeEnvironment.getApplication()
        ShadowTextToSpeech.addVoice(
            Voice(
                "cmn-cn-x-ssa-local",
                java.util.Locale.CHINA,
                Voice.QUALITY_NORMAL,
                Voice.LATENCY_NORMAL,
                false,
                emptySet(),
            )
        )
        var readyChangedCount = 0
        val probe = AndroidTtsHealthProbe(app) { readyChangedCount++ }
        val engine = ReflectionHelpers.getField<OfflineTtsEngine>(probe, "engine")
        val rawTts = ReflectionHelpers.getField<TextToSpeech>(engine, "tts")

        shadowOf(rawTts).onInitListener?.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(probe.isEngineReady())
        assertTrue(probe.isChineseOfflineAvailable())
        assertEquals(1, readyChangedCount)

        var doneCount = 0
        val errors = mutableListOf<String>()
        probe.speakTestPhrase(
            text = "试播正文",
            onDone = { doneCount++ },
            onError = { errors.add(it) },
        )
        @Suppress("UNCHECKED_CAST")
        val callbacks = ReflectionHelpers.getField<java.util.concurrent.ConcurrentHashMap<String, Any>>(
            engine,
            "callbacks",
        )
        val utteranceId = callbacks.keys.single()
        shadowOf(rawTts).utteranceProgressListener?.onDone(utteranceId)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, doneCount)
        assertTrue(errors.isEmpty())

        probe.shutdown()
        shadowOf(rawTts).onInitListener?.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(probe.isEngineReady())
        assertEquals(1, readyChangedCount)
    }


    @Test
    fun `micless peripheral keeps voice checkup green and ignores wake catalog errors`() {
        val report = ReadinessDiagnostics.evaluate(
            fullReadyInput().copy(
                peripheralMicState = HidMicState.ABSENT,
                voiceSourceMode = VoiceSourceMode.AUTO,
                wakeWordsCount = 0,
                wakeCatalogError = "读取板载唤醒词失败：无可用模型",
                recordAudioGranted = false,
            )
        )
        val item = report.item("asr_and_wake")!!
        assertTrue("无麦单板不得误报唤醒词异常: ${item.reason}", item.ready)
        assertTrue(item.reason.contains("无外接麦"))
        assertTrue(item.reason.contains("手机麦"))
        assertFalse(report.light(ReadinessLightId.VOICE_WAKE_AND_TTS).severity == ReadinessSeverity.WARNING)
    }

    @Test
    fun `forced phone mic requires record permission honestly while auto mode keeps lazy request`() {
        val forced = ReadinessDiagnostics.evaluate(
            fullReadyInput().copy(
                peripheralMicState = HidMicState.ABSENT,
                voiceSourceMode = VoiceSourceMode.PHONE,
                recordAudioGranted = false,
            )
        )
        val item = forced.item("asr_and_wake")!!
        assertFalse(item.ready)
        assertEquals(QuickFixAction.REQUEST_RECORD_PERMISSION, item.fixAction)

        val forcedGranted = ReadinessDiagnostics.evaluate(
            fullReadyInput().copy(
                peripheralMicState = HidMicState.ABSENT,
                voiceSourceMode = VoiceSourceMode.PHONE,
                recordAudioGranted = true,
            )
        )
        assertTrue(forcedGranted.item("asr_and_wake")!!.ready)

        val peripheralForced = ReadinessDiagnostics.evaluate(
            fullReadyInput().copy(
                peripheralMicState = HidMicState.ABSENT,
                voiceSourceMode = VoiceSourceMode.PERIPHERAL,
            )
        )
        assertFalse(peripheralForced.item("asr_and_wake")!!.ready)
        assertTrue(peripheralForced.item("asr_and_wake")!!.reason.contains("强制外设麦"))
    }

    @Test
    fun `forced phone mic on an onboard-mic board states the real hardware shape`() {
        val item = ReadinessDiagnostics.evaluate(
            fullReadyInput().copy(
                peripheralMicState = HidMicState.READY,
                voiceSourceMode = VoiceSourceMode.PHONE,
                recordAudioGranted = true,
            )
        ).item("asr_and_wake")!!
        assertTrue("必须承认板载麦仍存在: ${item.reason}", item.reason.contains("已连接板载麦"))
        assertTrue("必须说明当前强制手机麦: ${item.reason}", item.reason.contains("强制使用手机麦克风"))
        assertFalse(item.reason.contains("无外接麦"))
    }

    @Test
    fun `settings wake page explains micless boards instead of showing wake word list`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val group = LinearLayout(activity)
        SettingsUiBuilder.renderWakeWordsPage(
            context = activity,
            listGroup = group,
            connected = true,
            words = listOf("nihaoxiaozhi"),
            activeWord = "nihaoxiaozhi",
            catalogError = null,
            micAbsent = true,
            onSelectWord = {},
            onOpenConnectSheet = {},
        )
        val texts = (0 until group.childCount).mapNotNull { index ->
            (group.getChildAt(index) as? android.view.ViewGroup)?.let { box ->
                (0 until box.childCount).mapNotNull { (box.getChildAt(it) as? TextView)?.text?.toString() }
            }?.joinToString(" ")
        }.joinToString(" ")
        assertTrue(texts.contains("无外接麦克风"))
        assertTrue(texts.contains("BOOT"))
        activity.finish()
    }

    @Test
    fun `minimal mode redirects main activity to bridge home`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        MainActivity.secretStoreFactory = { secrets }
        LocalAgentStore(app, secrets).saveConfig(testAgentConfig(minimalMode = true))
        MainActivity.ttsProbeFactory = { _, _ -> FakeTtsProbe() }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val intent = shadowOf(controller.get()).nextStartedActivity
        assertEquals(BridgeHomeActivity::class.java.name, intent.component?.className)
        assertTrue(controller.get().isFinishing)
    }

    @Test
    fun `main top badge honestly distinguishes micless board from onboard mic board`() {
        val secrets = InMemorySecretStore()
        MainActivity.secretStoreFactory = { secrets }
        LocalAgentStore(RuntimeEnvironment.getApplication(), secrets).saveConfig(testAgentConfig())
        MainActivity.ttsProbeFactory = { _, _ -> FakeTtsProbe() }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()
        val badge = activity.findViewById<TextView>(R.id.tvEspBadgeText)

        fun install(mic: HidMicState) {
            val client = BleHidClient(object : com.obot.app.bridge.HidTransport {
                override fun write(line: String): String =
                    if (line.startsWith("hello")) "ok hello" else "${line.substringBefore(' ')} ok"
                override fun state(): com.obot.app.bridge.LinkState =
                    com.obot.app.bridge.LinkState.CONNECTED
                override fun close() = Unit
            }).apply { connect() }
            StandaloneAgentHost.installTestPeripheral(
                client = client,
                snapshot = PeripheralStatusSnapshot(
                    connected = true,
                    linkSummary = "外设已连接（模式：ble_abs）",
                    mode = com.obot.app.bridge.HidMode.BLE_ABS,
                    hidReady = true,
                    bleHidReady = true,
                    micState = mic,
                ),
            )
            shadowOf(Looper.getMainLooper()).idle()
        }

        install(HidMicState.ABSENT)
        assertEquals("蓝牙直触 · 无麦", badge.text.toString())
        install(HidMicState.READY)
        assertEquals("蓝牙直触 · 板载麦", badge.text.toString())
        install(HidMicState.UNKNOWN)
        assertEquals("蓝牙直触", badge.text.toString())
        controller.pause().stop().destroy()
    }


    @Test
    fun `settings voice source row opens sheet and persists forced phone mic in encrypted config`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        MainActivity.ttsProbeFactory = { _, _ -> FakeTtsProbe() }
        val store = LocalAgentStore(app, secrets)
        store.saveConfig(testAgentConfig(vlmBaseUrl = "https://vlm.example.com", vlmApiKey = "k", vlmModel = "m"))
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()
        val group = activity.findViewById<LinearLayout>(R.id.llGroupPeripheral)
        val row = group.findViewWithTag<View>(SettingsUiBuilder.TAG_ROW_VOICE_SOURCE)
        assertNotNull(row)
        row.performClick()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.panelVoiceSource).visibility)
        activity.findViewById<View>(R.id.rbVoiceSourcePhone).performClick()
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
        while (store.loadConfig().voiceSourceMode != VoiceSourceMode.PHONE && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertEquals(VoiceSourceMode.PHONE, store.loadConfig().voiceSourceMode)
        controller.pause().stop().destroy()
        AgentSettingsActivity.secretStoreFactory = null
    }

    @Test
    fun `settings voice source switch syncs forced phone mic byte to firmware`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        MainActivity.ttsProbeFactory = { _, _ -> FakeTtsProbe() }
        val store = LocalAgentStore(app, secrets)
        store.saveConfig(testAgentConfig(vlmBaseUrl = "https://vlm.example.com", vlmApiKey = "k", vlmModel = "m"))
        val writes = java.util.concurrent.CopyOnWriteArrayList<Byte>()
        val done = java.util.concurrent.CountDownLatch(1)
        val runtime = StandaloneVoiceRuntime(
            context = app,
            transportProvider = { null },
            runGoal = { RunResult(LocalAgentRuntime.STATUS_FINISHED, 1) },
            onHardStop = {},
            ttsEngine = object : TtsEngine {
                override fun speak(text: String, onDone: () -> Unit, onError: (String) -> Unit) = onDone()
                override fun stop() = Unit
                override fun chineseOfflineAvailable(): Boolean = true
            },
            writeVoiceControl = { cmd ->
                writes += cmd
                done.countDown()
                true
            },
        )
        try {
            StandaloneAgentHost.installTestVoiceRuntime(runtime)
            val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
            shadowOf(Looper.getMainLooper()).idle()
            val activity = controller.get()
            val row = activity.findViewById<LinearLayout>(R.id.llGroupPeripheral)
                .findViewWithTag<View>(SettingsUiBuilder.TAG_ROW_VOICE_SOURCE)
            row.performClick()
            activity.findViewById<View>(R.id.rbVoiceSourcePhone).performClick()
            var synced = false
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
            while (!synced && System.nanoTime() < deadline) {
                synced = done.await(50, java.util.concurrent.TimeUnit.MILLISECONDS)
                shadowOf(Looper.getMainLooper()).idle()
            }
            assertTrue("设置切换必须下发收音源模式字节", synced)
            assertEquals(listOf(BleVoiceGatt.CMD_PHONE_MIC_FORCED), writes.toList())

            activity.findViewById<View>(R.id.rbVoiceSourceAuto).performClick()
            val autoDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
            while (writes.size < 2 && System.nanoTime() < autoDeadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals(
                listOf(BleVoiceGatt.CMD_PHONE_MIC_FORCED, BleVoiceGatt.CMD_PHONE_MIC_AUTO),
                writes.toList(),
            )
            controller.pause().stop().destroy()
        } finally {
            runtime.shutdown()
            StandaloneAgentHost.resetForTest()
            AgentSettingsActivity.secretStoreFactory = null
        }
    }

    private fun rowTexts(root: View, tag: String): String {
        val row = root.findViewWithTag<View>(tag) ?: return ""
        val sb = StringBuilder()
        fun visit(view: View) {
            if (view is TextView) sb.append(view.text).append('\n')
            if (view is android.view.ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i))
            }
        }
        visit(row)
        return sb.toString()
    }

    private fun installPeripheralMic(mic: HidMicState) {
        val client = BleHidClient(object : HidTransport {
            override fun write(line: String): String =
                if (line.startsWith("hello")) "ok hello" else "${line.substringBefore(' ')} ok"
            override fun state(): LinkState = LinkState.CONNECTED
            override fun close() = Unit
        }).apply { connect() }
        StandaloneAgentHost.installTestPeripheral(
            client = client,
            snapshot = PeripheralStatusSnapshot(
                connected = true,
                linkSummary = "外设已连接（模式：ble_abs）",
                mode = HidMode.BLE_ABS,
                hidReady = true,
                bleHidReady = true,
                micState = mic,
            ),
        )
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `settings peripheral status shows board id when connected`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        MainActivity.ttsProbeFactory = { _, _ -> FakeTtsProbe() }
        LocalAgentStore(app, secrets).saveConfig(
            testAgentConfig(vlmBaseUrl = "https://vlm.example.com", vlmApiKey = "k", vlmModel = "m"),
        )
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()

        StandaloneAgentHost.installTestPeripheralSnapshot(
            PeripheralStatusSnapshot(
                connected = true,
                transport = com.obot.app.bridge.ControlTransport.USB_CDC,
                linkSummary = "USB 有线直连",
                mode = HidMode.USB_ABS,
                hidReady = true,
                boardId = "obot-8uNeAugj",
            ),
        )
        shadowOf(Looper.getMainLooper()).idle()
        val statusText = activity.findViewById<TextView>(R.id.tvPeripheralStatus).text.toString()
        assertTrue("设置页外设行须回读板号，实际=$statusText", statusText.contains("板号 obot-8uNeAugj"))

        controller.pause().stop().destroy()
        AgentSettingsActivity.secretStoreFactory = null
    }

    @Test
    fun `settings peripheral group shows unified mic suffix and micless wake row copy`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        MainActivity.ttsProbeFactory = { _, _ -> FakeTtsProbe() }
        LocalAgentStore(app, secrets).saveConfig(
            testAgentConfig(vlmBaseUrl = "https://vlm.example.com", vlmApiKey = "k", vlmModel = "m"),
        )
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()

        installPeripheralMic(HidMicState.ABSENT)
        val connAbsent = rowTexts(activity.findViewById<View>(R.id.llGroupPeripheral), SettingsUiBuilder.TAG_ROW_ESP_CONN)
        assertTrue("设置页连接行须与主页徽章同后缀（无麦）: $connAbsent", connAbsent.contains("蓝牙直触 · 无麦"))
        val wakeAbsent = rowTexts(activity.findViewById<View>(R.id.llGroupPeripheral), SettingsUiBuilder.TAG_ROW_WAKE_WORD)
        assertTrue("无麦唤醒词行须提示无外接麦走手机麦: $wakeAbsent", wakeAbsent.contains("无外接麦 · 手机麦"))

        installPeripheralMic(HidMicState.READY)
        val connReady = rowTexts(activity.findViewById<View>(R.id.llGroupPeripheral), SettingsUiBuilder.TAG_ROW_ESP_CONN)
        assertTrue("设置页连接行须与主页徽章同后缀（板载麦）: $connReady", connReady.contains("蓝牙直触 · 板载麦"))
        val wakeReady = rowTexts(activity.findViewById<View>(R.id.llGroupPeripheral), SettingsUiBuilder.TAG_ROW_WAKE_WORD)
        assertFalse("带麦唤醒词行不得误报无外接麦: $wakeReady", wakeReady.contains("无外接麦 · 手机麦"))

        controller.pause().stop().destroy()
        AgentSettingsActivity.secretStoreFactory = null
    }

    @Test
    fun `settings voice source radio rolls back when saving fails`() {
        val writeFailing = object : com.obot.app.agent.SecretStore {
            override fun read(key: String): String? = null
            override fun write(key: String, value: String): Unit = throw IllegalStateException("read only")
        }
        AgentSettingsActivity.secretStoreFactory = { writeFailing }
        MainActivity.ttsProbeFactory = { _, _ -> FakeTtsProbe() }
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()
        val row = activity.findViewById<LinearLayout>(R.id.llGroupPeripheral)
            .findViewWithTag<View>(SettingsUiBuilder.TAG_ROW_VOICE_SOURCE)
        assertNotNull(row)
        row.performClick()
        val group = activity.findViewById<android.widget.RadioGroup>(R.id.rgVoiceSource)
        activity.findViewById<View>(R.id.rbVoiceSourcePhone).performClick()
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
        val status = activity.findViewById<TextView>(R.id.tvConfigStatus)
        while (!status.text.toString().contains("已恢复原设置") && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertEquals("保存失败须回滚单选到已保存模式", R.id.rbVoiceSourceAuto, group.checkedRadioButtonId)
        assertTrue("保存失败须提示已恢复原设置: ${status.text}", status.text.toString().contains("已恢复原设置"))
        val rowValue = rowTexts(activity.findViewById<View>(R.id.llGroupPeripheral), SettingsUiBuilder.TAG_ROW_VOICE_SOURCE)
        assertTrue("回滚后摘要须仍为自动模式: $rowValue", rowValue.contains("自动跟随外设"))
        controller.pause().stop().destroy()
        AgentSettingsActivity.secretStoreFactory = null
    }

    @Test
    fun `settings rapid voice source switches roll back to last saved mode when saves fail`() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val armBlocking = java.util.concurrent.atomic.AtomicBoolean(false)
        val blockingStore = object : com.obot.app.agent.SecretStore {
            override fun read(key: String): String? = null
            override fun write(key: String, value: String) {
                if (armBlocking.get()) {
                    entered.countDown()
                    release.await(3, java.util.concurrent.TimeUnit.SECONDS)
                }
                throw IllegalStateException("read only")
            }
        }
        AgentSettingsActivity.secretStoreFactory = { blockingStore }
        MainActivity.ttsProbeFactory = { _, _ -> FakeTtsProbe() }
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()
        val group = activity.findViewById<android.widget.RadioGroup>(R.id.rgVoiceSource)
        val row = activity.findViewById<LinearLayout>(R.id.llGroupPeripheral)
            .findViewWithTag<View>(SettingsUiBuilder.TAG_ROW_VOICE_SOURCE)
        row.performClick()

        armBlocking.set(true)
        activity.findViewById<View>(R.id.rbVoiceSourcePhone).performClick()
        assertTrue("首个保存须进入阻塞写入", entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
        // 保存窗口内快速切到强制板载麦：首个保存失败不得回滚覆盖这次新选择。
        activity.findViewById<View>(R.id.rbVoiceSourcePeripheral).performClick()
        release.countDown()

        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        val status = activity.findViewById<TextView>(R.id.tvConfigStatus)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (status.text.toString().contains("已恢复原设置")) break
            Thread.sleep(10)
        }
        assertTrue("两次保存失败后须提示恢复原设置: ${status.text}", status.text.toString().contains("已恢复原设置"))
        assertEquals("回滚目标须为最后已保存模式（自动），而非中间模式", R.id.rbVoiceSourceAuto, group.checkedRadioButtonId)
        val persisted = ReflectionHelpers.getField<AgentConfig>(activity, "currentConfig").voiceSourceMode
        assertEquals(VoiceSourceMode.AUTO, persisted)
        controller.pause().stop().destroy()
        AgentSettingsActivity.secretStoreFactory = null
    }

    @Test
    fun `settings rapid switch first save success second failure resyncs rolled back mode to firmware`() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val armBlocking = java.util.concurrent.atomic.AtomicBoolean(false)
        val failSubsequent = java.util.concurrent.atomic.AtomicBoolean(false)
        val values = java.util.concurrent.ConcurrentHashMap<String, String>()
        val blockingStore = object : com.obot.app.agent.SecretStore {
            override fun read(key: String): String? = values[key]
            override fun write(key: String, value: String) {
                if (armBlocking.getAndSet(false)) {
                    entered.countDown()
                    release.await(3, java.util.concurrent.TimeUnit.SECONDS)
                    values[key] = value
                    return
                }
                if (failSubsequent.get()) throw IllegalStateException("read only")
                values[key] = value
            }
        }
        AgentSettingsActivity.secretStoreFactory = { blockingStore }
        MainActivity.ttsProbeFactory = { _, _ -> FakeTtsProbe() }
        val writes = java.util.concurrent.CopyOnWriteArrayList<Byte>()
        val runtime = StandaloneVoiceRuntime(
            context = RuntimeEnvironment.getApplication(),
            transportProvider = { null },
            runGoal = { RunResult(LocalAgentRuntime.STATUS_FINISHED, 1) },
            onHardStop = {},
            ttsEngine = object : TtsEngine {
                override fun speak(text: String, onDone: () -> Unit, onError: (String) -> Unit) = onDone()
                override fun stop() = Unit
                override fun chineseOfflineAvailable(): Boolean = true
            },
            writeVoiceControl = { cmd ->
                writes += cmd
                true
            },
        )
        try {
            StandaloneAgentHost.installTestVoiceRuntime(runtime)
            val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
            shadowOf(Looper.getMainLooper()).idle()
            val activity = controller.get()
            val group = activity.findViewById<android.widget.RadioGroup>(R.id.rgVoiceSource)
            val row = activity.findViewById<LinearLayout>(R.id.llGroupPeripheral)
                .findViewWithTag<View>(SettingsUiBuilder.TAG_ROW_VOICE_SOURCE)
            row.performClick()

            armBlocking.set(true)
            activity.findViewById<View>(R.id.rbVoiceSourcePhone).performClick()
            assertTrue("首个保存须进入阻塞写入", entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            activity.findViewById<View>(R.id.rbVoiceSourcePeripheral).performClick()
            failSubsequent.set(true)
            release.countDown()

            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline && writes.isEmpty()) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals(
                "次存失败回滚到首存模式后须补下发该模式字节",
                listOf(BleVoiceGatt.CMD_PHONE_MIC_FORCED),
                writes.toList(),
            )
            assertEquals(R.id.rbVoiceSourcePhone, group.checkedRadioButtonId)
            val persisted = ReflectionHelpers.getField<AgentConfig>(activity, "currentConfig").voiceSourceMode
            assertEquals(VoiceSourceMode.PHONE, persisted)
            controller.pause().stop().destroy()
        } finally {
            runtime.shutdown()
            StandaloneAgentHost.resetForTest()
            AgentSettingsActivity.secretStoreFactory = null
        }
    }

    @Test
    fun `settings voice source radio rolls back when config store is unreadable`() {
        val readFailing = object : com.obot.app.agent.SecretStore {
            override fun read(key: String): String? = throw IllegalStateException("cannot decrypt")
            override fun write(key: String, value: String) = Unit
        }
        AgentSettingsActivity.secretStoreFactory = { readFailing }
        MainActivity.ttsProbeFactory = { _, _ -> FakeTtsProbe() }
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()
        val row = activity.findViewById<LinearLayout>(R.id.llGroupPeripheral)
            .findViewWithTag<View>(SettingsUiBuilder.TAG_ROW_VOICE_SOURCE)
        assertNotNull(row)
        row.performClick()
        val group = activity.findViewById<android.widget.RadioGroup>(R.id.rgVoiceSource)
        activity.findViewById<View>(R.id.rbVoiceSourcePhone).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("配置不可写时单选须回滚到已保存模式", R.id.rbVoiceSourceAuto, group.checkedRadioButtonId)
        val status = activity.findViewById<TextView>(R.id.tvConfigStatus)
        assertTrue("配置不可写须给出提示: ${status.text}", status.text.toString().contains("配置不可写"))
        val persisted = ReflectionHelpers.getField<AgentConfig>(activity, "currentConfig").voiceSourceMode
        assertEquals("配置不可写时内存配置不得改写", VoiceSourceMode.AUTO, persisted)
        controller.pause().stop().destroy()
        AgentSettingsActivity.secretStoreFactory = null
    }
    @Test
    fun `computer control readiness needs only accessibility and connected peripheral`() {
        // 就绪判定只依赖无障碍绑定与外设连接；空口令/零 VLM 不参与判定。
        assertTrue(ComputerControlReadiness.isReady(accessibilityBound = true, peripheralConnected = true))
        assertEquals(null, ComputerControlReadiness.blocker(true, true))
        assertEquals("无障碍看屏服务未绑定", ComputerControlReadiness.blocker(false, true))
        assertEquals("外设未连接", ComputerControlReadiness.blocker(true, false))
    }

}
