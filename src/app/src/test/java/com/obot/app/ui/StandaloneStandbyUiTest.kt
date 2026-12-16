package com.obot.app.ui

import com.obot.app.agent.testAgentConfig
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.app.Notification
import android.app.NotificationManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import com.obot.app.R
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.AgentStopHub
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.PeripheralStatusSnapshot
import com.obot.app.agent.SecretStore
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.bridge.BleHidClient
import com.obot.app.bridge.HidMode
import com.obot.app.bridge.HidTransport
import com.obot.app.bridge.LinkState
import com.obot.app.service.ObotAccessibilityService
import com.obot.app.service.HardStopReceiver
import com.obot.app.service.SharingNotification
import com.obot.app.service.StandbyMode
import com.obot.app.service.StopSharingReceiver
import com.obot.app.ui.PermissionRequestActivity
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
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class StandaloneStandbyUiTest {
    private var service: ServiceController<ObotAccessibilityService>? = null

    private class InMemorySecrets : SecretStore {
        val values = ConcurrentHashMap<String, String>()
        override fun read(key: String): String? = values[key]
        override fun write(key: String, value: String) { values[key] = value }
    }

    private class StubTransport(
        private val onReset: () -> Unit = {},
    ) : HidTransport {
        val writes = CopyOnWriteArrayList<String>()
        override fun write(line: String): String {
            writes.add(line)
            if (line.startsWith("hello")) return "ok hello"
            val id = line.substringBefore(' ')
            if (line.endsWith(" reset")) onReset()
            return "$id ok"
        }

        override fun writeEmergency(line: String): String = write(line)
        override fun state(): LinkState = LinkState.CONNECTED
        override fun close() = Unit
    }

    @Before
    fun setUp() {
        StandaloneAgentHost.resetForTest()
    }

    @After
    fun tearDown() {
        MainActivity.secretStoreFactory = null
        AgentSettingsActivity.secretStoreFactory = null
        ObotAccessibilityService.instance?.stopSharing()
        service?.destroy()
        StandaloneAgentHost.resetForTest()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun connectService() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        service = controller
        ReflectionHelpers.callInstanceMethod<Void>(controller.get(), "onServiceConnected")
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `settings standby sheet starts standalone standby without retired mac pairing or wifi and builds stop and hard-stop notification`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecrets()
        AgentSettingsActivity.secretStoreFactory = { secrets }

        app.getSharedPreferences("obot_recovery", Context.MODE_PRIVATE).edit().clear().commit()
        val cm = app.getSystemService(ConnectivityManager::class.java)
        shadowOf(cm).setDefaultNetworkActive(false)
        LocalAgentStore(app, secrets).saveConfig(
            testAgentConfig(
                vlmBaseUrl = "https://vlm.example.com",
                vlmApiKey = "test-key",
                vlmModel = "vlm-1",
            )
        )
        connectService()

        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.openSheet(SettingsSheetKind.STANDBY_CHECKUP)
            shadowOf(Looper.getMainLooper()).idle()
            val standbyButton = activity.findViewById<Button>(R.id.btnSheetToggleStandby)
            standbyButton.performClick()
            shadowOf(Looper.getMainLooper()).idle()

            val state = ObotAccessibilityService.state.value
            assertTrue(state.sharing)
            assertEquals(StandbyMode.STANDALONE, state.standbyMode)
            assertEquals(0L, state.onDemandCaptures)

            val notification = SharingNotification(app).build(standalone = true)
            val actionTitles = notification.actions.map { it.title.toString() }
            assertEquals(listOf("暂停/停止待命", "停止释放"), actionTitles)

            StopSharingReceiver().onReceive(app, Intent())
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(ObotAccessibilityService.state.value.sharing)
            assertEquals(StandbyMode.NONE, ObotAccessibilityService.state.value.standbyMode)
        }
    }

    @Test
    fun `physical wake enters standalone standby without retired mac pairing and yields screen`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecrets()
        MainActivity.secretStoreFactory = { secrets }

        app.getSharedPreferences("obot_recovery", Context.MODE_PRIVATE).edit().clear().commit()
        LocalAgentStore(app, secrets).saveConfig(
            testAgentConfig(
                vlmBaseUrl = "https://vlm.example.com",
                vlmApiKey = "test-key",
                vlmModel = "vlm-1",
            )
        )
        connectService()

        val wakeIntent = Intent(Intent.ACTION_VIEW, Uri.parse("obot://wake"))
        val controller = Robolectric.buildActivity(MainActivity::class.java, wakeIntent).setup()
        shadowOf(Looper.getMainLooper()).idle()

        val state = ObotAccessibilityService.state.value
        assertTrue(state.sharing)
        assertEquals(StandbyMode.STANDALONE, state.standbyMode)
        assertEquals(0L, state.onDemandCaptures)
        assertTrue("唤醒进入独立待命后应退回后台交还屏幕", controller.get().isFinishing)
        controller.pause().stop().destroy()
    }

    @Test
    fun `notification hard stop receiver cancels in-flight callback and releases real host peripheral`() {
        val resetLatch = CountDownLatch(1)
        val transport = StubTransport(onReset = { resetLatch.countDown() })
        val client = BleHidClient(transport).apply { connect() }
        StandaloneAgentHost.installTestPeripheral(client)
        StandaloneAgentHost.ensureInitialized()

        var inFlightCancelled = false
        AgentStopHub.controller().register { inFlightCancelled = true }

        HardStopReceiver().onReceive(RuntimeEnvironment.getApplication(), Intent())

        assertTrue("通知栏急停必须取消在途请求", inFlightCancelled)
        assertTrue(AgentStopHub.controller().isStopped())
        assertTrue("通知栏急停必须下发外设 reset 释放", resetLatch.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun `main page hard stop button cancels in-flight callback and releases host peripheral`() {
        val secrets = InMemorySecrets()
        MainActivity.secretStoreFactory = { secrets }
        LocalAgentStore(RuntimeEnvironment.getApplication(), secrets).saveConfig(
            testAgentConfig(
                vlmBaseUrl = "https://vlm.example.com",
                vlmApiKey = "test-key",
                vlmModel = "vlm-1",
            )
        )
        val resetLatch = CountDownLatch(1)
        val transport = StubTransport(onReset = { resetLatch.countDown() })
        val client = BleHidClient(transport).apply { connect() }
        StandaloneAgentHost.installTestPeripheral(client)
        StandaloneAgentHost.ensureInitialized()

        var inFlightCancelled = false
        AgentStopHub.controller().register { inFlightCancelled = true }

        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            shadowOf(Looper.getMainLooper()).idle()
            controller.get().findViewById<Button>(R.id.btnMainHardStop).performClick()
            shadowOf(Looper.getMainLooper()).idle()
        }

        assertTrue("主页急停按钮必须取消在途请求", inFlightCancelled)
        assertTrue(AgentStopHub.controller().isStopped())
        assertTrue("主页急停按钮必须下发外设 reset 释放", resetLatch.await(2, TimeUnit.SECONDS))
    }

    // 原 `settings applies connected board wake word and releases HID through hard stop` 断言界面直出原始拼音 "nihaoxiaozhi"/"sophia"，随唤醒词中文化语义失效，已按 AGENTS.md 替换为中文展示 + 底层 ID 下发验证。
    @Test
    fun `settings displays localized chinese wake words while sending firmware word ids and releases HID`() {
        val secrets = InMemorySecrets()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        val store = LocalAgentStore(RuntimeEnvironment.getApplication(), secrets)
        val settings = testAgentConfig(vlmModel = "model")
        store.saveConfig(settings)
        val released = CountDownLatch(1)
        val transport = StubTransport { released.countDown() }
        val client = BleHidClient(transport).apply { connect() }
        StandaloneAgentHost.installTestPeripheral(
            client = client,
            snapshot = PeripheralStatusSnapshot(
                connected = true,
                mode = HidMode.BLE_ABS,
                wakeWords = listOf("nihaoxiaozhi", "haixiaoou", "xiaoyutongxue", "sophia"),
                activeWakeWord = "nihaoxiaozhi",
            ),
        )
        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val peripheral = activity.findViewById<TextView>(R.id.tvPeripheralStatus)
            val spinner = activity.findViewById<Spinner>(R.id.spinnerWakeWord)
            val apply = activity.findViewById<Button>(R.id.btnApplyWakeWord)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(apply.isEnabled)
            assertTrue("状态栏应显示中文唤醒词你好小智: ${peripheral.text}", peripheral.text.contains("你好小智"))
            assertFalse("状态栏不应直接暴露原始拼音 nihaoxiaozhi: ${peripheral.text}", peripheral.text.contains("nihaoxiaozhi"))
            assertEquals("你好小智", spinner.adapter.getItem(0))
            assertEquals("嗨小欧", spinner.adapter.getItem(1))
            assertEquals("小宇同学", spinner.adapter.getItem(2))
            assertEquals("Sophia", spinner.adapter.getItem(3))

            val haixiaoouRow = activity.findViewById<View>(R.id.llWakeWordsListGroup)
                .findViewWithTag<View>(SettingsUiBuilder.TAG_WAKE_ITEM_PREFIX + "haixiaoou")
            val rowTexts = mutableListOf<String>()
            fun collect(v: View) {
                if (v is TextView) rowTexts += v.text.toString()
                if (v is ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i))
            }
            collect(haixiaoouRow)
            assertTrue("唤醒词列表行应显示「嗨小欧」: $rowTexts", rowTexts.contains("嗨小欧"))
            assertFalse("唤醒词列表行不应直接显示拼音 haixiaoou: $rowTexts", rowTexts.contains("haixiaoou"))

            haixiaoouRow.performClick()
            val haixiaoouDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!peripheral.text.contains("嗨小欧") && System.nanoTime() < haixiaoouDeadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertTrue(transport.writes.any { it.endsWith(" wake_set haixiaoou") })
            assertTrue(peripheral.text.contains("嗨小欧"))

            spinner.setSelection(3)
            apply.performClick()
            val sophiaDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!peripheral.text.contains("Sophia") && System.nanoTime() < sophiaDeadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertTrue(transport.writes.any { it.endsWith(" wake_set sophia") })
            assertTrue(peripheral.text.contains("Sophia"))
            assertEquals(settings, store.loadConfig())

            var cancelled = false
            AgentStopHub.controller().register { cancelled = true }
            activity.findViewById<Button>(R.id.btnHardStop).performClick()
            assertTrue(cancelled)
            assertTrue(released.await(2, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `settings disables wake word apply and displays explicit catalog errors without default fallback`() {
        val secrets = InMemorySecrets()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        val transport = StubTransport()
        val client = BleHidClient(transport).apply { connect() }
        StandaloneAgentHost.installTestPeripheral(
            client = client,
            snapshot = PeripheralStatusSnapshot(
                connected = true,
                mode = HidMode.BLE_ABS,
                wakeWords = emptyList(),
                activeWakeWord = "",
                wakeCatalogError = "读取唤醒词失败：err wake disabled",
            ),
        )
        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val peripheral = activity.findViewById<TextView>(R.id.tvPeripheralStatus)
            val spinner = activity.findViewById<Spinner>(R.id.spinnerWakeWord)
            val apply = activity.findViewById<Button>(R.id.btnApplyWakeWord)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(0, spinner.adapter.count)
            assertTrue(!apply.isEnabled)
            assertTrue(peripheral.text.contains("读取唤醒词失败"))

            StandaloneAgentHost.disconnectPeripheral()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, spinner.adapter.count)
            assertTrue(!apply.isEnabled)
            assertTrue(peripheral.text.contains("已断开"))
        }
    }

    @Test
    fun `settings displays ble pairing status and triggers controlled unpair`() {
        val secrets = InMemorySecrets()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        val transport = object : HidTransport {
            val writes = CopyOnWriteArrayList<String>()
            var state = LinkState.CONNECTED

            override fun write(line: String): String {
                writes.add(line)
                if (line.startsWith("hello")) return "ok hello"
                val id = line.substringBefore(' ')
                if (line.endsWith(" status")) {
                    return "$id ok {\"mode\":\"ble_abs\",\"usb\":\"asleep\",\"ble\":\"ok\",\"ble_abs\":true,\"path_guard\":true," +
                        "\"keyboard\":false,\"ble_paired\":true,\"pairing_window_open\":false," +
                        "\"pairing_window_remaining_sec\":0}"
                }
                if (line.endsWith(" wake_list")) {
                    return "$id ok {\"active\":\"nihaoxiaozhi\",\"words\":[\"nihaoxiaozhi\"]}"
                }
                return "$id ok"
            }

            override fun state(): LinkState = state
            override fun close() {
                state = LinkState.DISCONNECTED
            }
        }
        val client = BleHidClient(transport).apply { connect() }
        val snapshot = StandaloneAgentHost.buildConnectedPeripheralSnapshot(client)
        assertEquals(true, snapshot.blePaired)
        assertEquals(false, snapshot.pairingWindowOpen)
        assertEquals(0, snapshot.pairingWindowRemainingSec)
        StandaloneAgentHost.installTestPeripheral(client = client, snapshot = snapshot)

        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val peripheral = activity.findViewById<TextView>(R.id.tvPeripheralStatus)
            val unpairButton = activity.findViewById<Button>(R.id.btnUnpairPeripheral)
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(unpairButton.isEnabled)
            assertTrue(peripheral.text.contains("已绑定"))

            unpairButton.performClick()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (StandaloneAgentHost.peripheralState.value.connected && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(transport.writes.any { it.endsWith(" unpair") })
            assertFalse(StandaloneAgentHost.peripheralState.value.connected)
            assertFalse(unpairButton.isEnabled)
            assertEquals(false, StandaloneAgentHost.peripheralState.value.blePaired)
            assertEquals(true, StandaloneAgentHost.peripheralState.value.pairingWindowOpen)
        }
    }

    // 原 `settings displays pairing window countdown, closed window copy, and preserves connection on unpair error`
    // 已随 t0211 退役 180 秒配对窗倒计时语义整体替换，下方用例覆盖持续开窗无倒计时、关窗与解绑失败保留连接。
    @Test
    fun `settings displays persistent open pairing window without countdown, closed window copy, and preserves connection on unpair error`() {
        val secrets = InMemorySecrets()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        val disconnectedTransport = object : HidTransport {
            override fun write(line: String): String = "err disconnected"
            override fun state(): LinkState = LinkState.DISCONNECTED
            override fun close() = Unit
        }
        val openSnap = PeripheralStatusSnapshot(
            connected = false,
            linkSummary = "外设未连接",
            blePaired = false,
            pairingWindowOpen = true,
            pairingWindowRemainingSec = 120,
        )
        StandaloneAgentHost.installTestPeripheral(
            client = BleHidClient(disconnectedTransport),
            snapshot = openSnap,
        )
        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { controller ->
            val peripheral = controller.get().findViewById<TextView>(R.id.tvPeripheralStatus)
            val unpairButton = controller.get().findViewById<Button>(R.id.btnUnpairPeripheral)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(unpairButton.isEnabled)
            val text = peripheral.text.toString()
            assertTrue("持续开窗应展示配对窗开放中，实际=$text", text.contains("配对窗开放中"))
            assertFalse("持续开窗不得展示已退役倒计时，实际=$text", text.contains("剩余"))
            assertFalse("持续开窗不得展示残余秒数 120，实际=$text", text.contains("120"))
            assertFalse("持续开窗不得提及 3 分钟超时，实际=$text", text.contains("3 分钟"))
        }

        val closedSnap = PeripheralStatusSnapshot(
            connected = false,
            linkSummary = "外设未连接",
            blePaired = false,
            pairingWindowOpen = false,
            pairingWindowRemainingSec = 0,
        )
        StandaloneAgentHost.installTestPeripheral(
            client = BleHidClient(disconnectedTransport),
            snapshot = closedSnap,
        )
        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { controller ->
            val peripheral = controller.get().findViewById<TextView>(R.id.tvPeripheralStatus)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(peripheral.text.contains("未绑定且配对窗已关闭"))
        }

        val errTransport = object : HidTransport {
            override fun write(line: String): String {
                if (line.startsWith("hello")) return "ok hello"
                val id = line.substringBefore(' ')
                if (line.endsWith(" unpair")) return "$id err unpair failed"
                return "$id ok"
            }

            override fun state(): LinkState = LinkState.CONNECTED
            override fun close() = Unit
        }
        val failingClient = BleHidClient(errTransport).apply { connect() }
        StandaloneAgentHost.installTestPeripheral(
            client = failingClient,
            snapshot = PeripheralStatusSnapshot(
                connected = true,
                linkSummary = "外设已连接（ble_abs）",
                blePaired = true,
                pairingWindowOpen = false,
                pairingWindowRemainingSec = 0,
            ),
        )
        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val configStatus = activity.findViewById<TextView>(R.id.tvConfigStatus)
            val unpairButton = activity.findViewById<Button>(R.id.btnUnpairPeripheral)
            shadowOf(Looper.getMainLooper()).idle()

            unpairButton.performClick()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!configStatus.text.contains("解除绑定失败") && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(StandaloneAgentHost.peripheralState.value.connected)
            assertTrue(unpairButton.isEnabled)
            assertTrue(configStatus.text.contains("解除绑定失败"))
        }
    }

    @Test
    fun `foreground app microphone capture upgrades the service without standby`() {
        connectService()
        val service = ObotAccessibilityService.instance!!
        assertFalse("非待命前台也应允许手机麦采集", ObotAccessibilityService.state.value.sharing)

        assertTrue(service.setMicrophoneForeground(true))
        assertTrue(ReflectionHelpers.getField<Boolean>(service, "microphoneForeground"))
        assertTrue(service.setMicrophoneForeground(false))
        assertFalse(ReflectionHelpers.getField<Boolean>(service, "microphoneForeground"))
    }

    @Test
    fun `standby microphone capture toggles the microphone foreground service type`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecrets()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        LocalAgentStore(app, secrets).saveConfig(
            testAgentConfig(
                vlmBaseUrl = "https://vlm.example.com",
                vlmApiKey = "test-key",
                vlmModel = "vlm-1",
            )
        )
        connectService()
        val service = ObotAccessibilityService.instance!!
        service.startStandaloneStandby()
        assertTrue(ObotAccessibilityService.state.value.sharing)
        assertEquals(
            "待命保活 + 手机麦采集必须叠加 microphone 类型",
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            ObotAccessibilityService.foregroundServiceType(microphone = true),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            ObotAccessibilityService.foregroundServiceType(microphone = false),
        )
        service.setMicrophoneForeground(true)
        assertTrue(ReflectionHelpers.getField<Boolean>(service, "microphoneForeground"))
        service.setMicrophoneForeground(false)
        assertFalse(ReflectionHelpers.getField<Boolean>(service, "microphoneForeground"))
    }

    @Test
    fun `standby record permission uses a standalone transparent activity and visible denied guidance`() {
        val app = RuntimeEnvironment.getApplication()
        StandaloneAgentHost.lastAppContext = app

        assertTrue(PermissionRequestActivity.requestRecordAudio(app))
        assertEquals(
            PermissionRequestActivity::class.java.name,
            shadowOf(app).nextStartedActivity?.component?.className,
        )

        StandaloneAgentHost.onRecordPermissionResult(granted = false)
        val manager = app.getSystemService(NotificationManager::class.java)
        val notification = shadowOf(manager).getNotification(1301)
        assertNotNull("拒绝录音权限必须在待命态给出可见引导", notification)
        assertEquals("录音权限被拒绝", notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertTrue(notification.actions.any { it.title.toString().contains("系统设置") })
    }

    @Test
    fun `standby starts without notification permission and keeps warning in status message`() {
        val app = RuntimeEnvironment.getApplication()
        val notificationManager = app.getSystemService(NotificationManager::class.java)
        shadowOf(notificationManager).setNotificationsEnabled(false)
        try {
            connectService()
            val service = ObotAccessibilityService.instance!!
            assertFalse(service.canShowControls())

            service.startStandaloneStandby()

            val state = ObotAccessibilityService.state.value
            assertEquals(StandbyMode.STANDALONE, state.standbyMode)
            assertTrue(state.sharing)
            assertTrue(state.message.contains("未允许通知"))

            shadowOf(notificationManager).setNotificationsEnabled(true)
            service.refreshStandbyMessage()
            val restored = ObotAccessibilityService.state.value
            assertEquals(StandbyMode.STANDALONE, restored.standbyMode)
            assertTrue(restored.sharing)
            assertEquals("独立待命中（闭眼休眠）", restored.message)
        } finally {
            shadowOf(notificationManager).setNotificationsEnabled(true)
        }
    }

    @Test
    fun `startup and standby never request record permission proactively`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecrets()
        MainActivity.secretStoreFactory = { secrets }
        LocalAgentStore(app, secrets).saveConfig(
            testAgentConfig(
                vlmBaseUrl = "https://vlm.example.com",
                vlmApiKey = "test-key",
                vlmModel = "vlm-1",
            )
        )
        var requests = 0
        StandaloneAgentHost.recordPermissionRequester = {
            requests++
            true
        }
        connectService()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        ObotAccessibilityService.instance?.startStandaloneStandby()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("启动与待命期不得主动索取录音权限", 0, requests)
        controller.pause().stop().destroy()
    }
}
