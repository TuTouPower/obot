package com.obot.app.ui

import com.obot.app.agent.testAgentConfig
import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import com.obot.app.R
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.AgentPackages
import com.obot.app.agent.CapsulePhase
import com.obot.app.agent.InMemorySecretStore
import com.obot.app.agent.LiveSessionState
import com.obot.app.agent.LocalAgentRuntime
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.PeripheralStatusSnapshot
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.agent.TaskRecord
import com.obot.app.bridge.BleHidClient
import com.obot.app.bridge.HidMode
import com.obot.app.bridge.HidTransport
import com.obot.app.bridge.LinkState
import com.obot.app.service.ObotAccessibilityService
import com.obot.app.service.CapsuleActions
import com.obot.app.service.CaptureShotResult
import com.obot.app.service.EdgeCapsuleViewBuilder
import com.obot.app.service.ObservedNode
import com.obot.app.service.ObservedWindow
import com.obot.app.service.StandbyMode
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [32], qualifiers = "w390dp-h844dp-xxhdpi")
class ObotVisualAndEndToEndTest {
    private var service: ServiceController<ObotAccessibilityService>? = null

    private class FakeTtsProbe : TtsHealthProbe {
        override fun isEngineReady(): Boolean = true
        override fun isChineseOfflineAvailable(): Boolean = true
        override fun speakTestPhrase(text: String, onDone: () -> Unit, onError: (String) -> Unit) = onDone()
        override fun shutdown() = Unit
    }

    private class RecordingHid : HidTransport {
        val writes = CopyOnWriteArrayList<String>()
        override fun write(line: String): String {
            writes += line
            if (line.startsWith("hello")) return "ok hello"
            return "${line.substringBefore(' ')} ok"
        }
        override fun writeEmergency(line: String): String = write(line)
        override fun state(): LinkState = LinkState.CONNECTED
        override fun close() = Unit
    }

    @Before
    fun setUp() {
        ReadinessCollector.offlineAsrStatusOverride = com.obot.app.voice.AsrAssetStatus(true)
        StandaloneAgentHost.resetForTest()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }

    @After
    fun tearDown() {
        ReadinessCollector.offlineAsrStatusOverride = null
        MainActivity.secretStoreFactory = null
        ThemePreferences.configStoreProvider = null
        MainActivity.ttsProbeFactory = null
        AgentSettingsActivity.secretStoreFactory = null
        ObotAccessibilityService.instance?.stopSharing()
        service?.destroy()
        StandaloneAgentHost.resetForTest()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun connectReadyEnvironment(
        app: Context,
        secrets: InMemorySecretStore,
        hid: RecordingHid,
    ) {
        val svc = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        service = svc
        ReflectionHelpers.callInstanceMethod<Void>(svc.get(), "onServiceConnected")
        svc.get().onDemandShotHook = { cb ->
            cb(CaptureShotResult.Success("QUJD", "frame-${System.nanoTime()}", 1L, 1080, 2400))
        }
        svc.get().observedWindowsHook = {
            listOf(
                ObservedWindow(
                    type = AccessibilityWindowInfo.TYPE_APPLICATION,
                    isActive = true,
                    packageName = AgentPackages.TEST_APP,
                    nodes = listOf(
                        ObservedNode(
                            label = "选购套餐",
                            bounds = Rect(120, 320, 520, 440),
                            clickable = true,
                            editable = false,
                            password = false,
                        ),
                    ),
                )
            )
        }
        shadowOf(app as android.app.Application).grantPermissions(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
        )
        val powerManager = app.getSystemService(PowerManager::class.java)
        shadowOf(powerManager).setIgnoringBatteryOptimizations(app.packageName, true)
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        val dev = adapter.getRemoteDevice("AA:BB:CC:DD:EE:01")
        shadowOf(dev).setName("obot HID")
        shadowOf(adapter).setBondedDevices(setOf(dev))

        LocalAgentStore(app, secrets).saveConfig(
            testAgentConfig(
                vlmBaseUrl = "https://vlm.example.com",
                vlmApiKey = "vlm-secret",
                vlmModel = "gpt-4o",
            )
        )
        val client = BleHidClient(hid).apply { connect() }
        StandaloneAgentHost.installTestPeripheral(
            client = client,
            snapshot = PeripheralStatusSnapshot(
                connected = true,
                linkSummary = "外设已连接（模式：usb_abs）",
                mode = HidMode.USB_ABS,
                hidReady = true,
                wakeWords = listOf("嗨小欧", "你好小智", "Sophia", "小宇同学", "Hi Joy"),
                activeWakeWord = "嗨小欧",
                blePaired = true,
                fwVersion = "0.4.1",
                otaSlot = "app0",
                otaState = "valid",
            ),
        )
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `renders full app screenshots in light and dark modes and verifies end to end user workflows`() {
        val outDirProp = System.getProperty("obot.screenshot.dir")
        val outDir = if (!outDirProp.isNullOrBlank()) File(outDirProp).apply { mkdirs() } else null

        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        MainActivity.secretStoreFactory = { secrets }
        AgentSettingsActivity.secretStoreFactory = { secrets }
        ThemePreferences.configStoreProvider = { ctx -> LocalAgentStore(ctx, secrets) }
        // t0177：种子全功能配置（等价存量升级缺字段语义），避免新鲜默认极简重定向干扰本用例
        LocalAgentStore(app, secrets).saveConfig(testAgentConfig(vlmBaseUrl = "", vlmApiKey = "", vlmModel = ""))
        MainActivity.ttsProbeFactory = { _, _ -> FakeTtsProbe() }

        ThemePreferences.replaceAndApply(app, ThemeMode.LIGHT)
        Robolectric.buildActivity(MainActivity::class.java).setup().use { ctrl ->
            shadowOf(Looper.getMainLooper()).idle()
            val act = ctrl.get()
            assertEquals(View.VISIBLE, act.findViewById<View>(R.id.llAlertStack).visibility)
            outDir?.let { renderViewPng(act.window.decorView, File(it, "03_app_alerts_light.png"), 1080, 2340) }
        }

        val hid = RecordingHid()
        connectReadyEnvironment(app, secrets, hid)
        val store = LocalAgentStore(app, secrets)
        val baseTime = System.currentTimeMillis() - 600_000L
        store.append(
            TaskRecord(
                id = "h1",
                goal = "给房东张姐微信转这个月房租 3200",
                status = LocalAgentRuntime.STATUS_ASK_USER,
                reply = "找到两位“张姐”：阳光花园房东、物业管家，转给哪位？",
                steps = 2,
                createdAtMs = baseTime,
                source = TaskRecord.SOURCE_TYPED,
            ),
            nowMs = baseTime,
        )
        store.append(
            TaskRecord(
                id = "h2",
                goal = "阳光花园房东",
                status = LocalAgentRuntime.STATUS_BLOCKED_RISK,
                reply = "张姐（阳光花园房东） · ¥3,200.00",
                steps = 4,
                createdAtMs = baseTime + 20_000L,
                source = TaskRecord.SOURCE_VOICE,
                wakeWord = "嗨小欧",
                blockedReason = "支付密码输入框",
            ),
            nowMs = baseTime + 20_000L,
        )
        store.append(
            TaskRecord(
                id = "h3",
                goal = "对比美团和京东秒送的瑞幸生椰拿铁大杯，别下单",
                status = LocalAgentRuntime.STATUS_FINISHED,
                reply = "瑞幸生椰拿铁（大杯）",
                steps = 5,
                createdAtMs = baseTime + 420_000L,
                notes = listOf("京东秒送：¥9.9 免运", "美团外卖：¥13.9"),
                noteProgress = "2/2",
                source = TaskRecord.SOURCE_VOICE,
                wakeWord = "嗨小欧",
            ),
            nowMs = baseTime + 420_000L,
        )

        Robolectric.buildActivity(MainActivity::class.java).setup().use { ctrl ->
            shadowOf(Looper.getMainLooper()).idle()
            val act = ctrl.get()
            assertEquals(View.GONE, act.findViewById<View>(R.id.llAlertStack).visibility)
            assertEquals("USB 直连", act.findViewById<TextView>(R.id.tvEspBadgeText).text.toString())
            outDir?.let { renderViewPng(act.window.decorView, File(it, "02_app_chat_light.png"), 1080, 2340) }

            val copyBtn = act.findViewById<View>(R.id.llChatStream)
                .findViewWithTag<View>(ChatStreamRenderer.TAG_COPY_BTN_PREFIX + "h3")
            assertNotNull(copyBtn)
            copyBtn.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            assertTrue(cm.primaryClip?.getItemAt(0)?.text?.toString().orEmpty().contains("京东秒送"))
        }

        RuntimeEnvironment.setQualifiers("w390dp-h844dp-night-xxhdpi")
        ThemePreferences.replaceAndApply(app, ThemeMode.DARK)
        Robolectric.buildActivity(MainActivity::class.java).setup().use { ctrl ->
            shadowOf(Looper.getMainLooper()).idle()
            outDir?.let { renderViewPng(ctrl.get().window.decorView, File(it, "01_app_chat_dark.png"), 1080, 2340) }
        }

        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { ctrl ->
            shadowOf(Looper.getMainLooper()).idle()
            outDir?.let { renderViewPng(ctrl.get().window.decorView, File(it, "04_app_settings_dark.png"), 1080, 2340) }
        }

        RuntimeEnvironment.setQualifiers("w390dp-h844dp-xxhdpi")
        ThemePreferences.replaceAndApply(app, ThemeMode.LIGHT)
        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { ctrl ->
            shadowOf(Looper.getMainLooper()).idle()
            val act = ctrl.get()
            outDir?.let { renderViewPng(act.window.decorView, File(it, "04_app_settings_light.png"), 1080, 2340) }

            act.findViewById<View>(R.id.llGroupPeripheral)
                .findViewWithTag<View>(SettingsUiBuilder.TAG_ROW_WAKE_WORD)
                .performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, act.findViewById<View>(R.id.llWakeWordsView).visibility)
            outDir?.let { renderViewPng(act.window.decorView, File(it, "05_app_wakewords_light.png"), 1080, 2340) }

            act.findViewById<View>(R.id.llWakeWordsListGroup)
                .findViewWithTag<View>(SettingsUiBuilder.TAG_WAKE_ITEM_PREFIX + "你好小智")
                .performClick()
            val wakeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (StandaloneAgentHost.peripheralState.value.activeWakeWord != "你好小智" && System.nanoTime() < wakeDeadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("你好小智", StandaloneAgentHost.peripheralState.value.activeWakeWord)
            assertTrue(hid.writes.any { it.endsWith(" wake_set 你好小智") })
            assertEquals(View.VISIBLE, act.findViewById<View>(R.id.llSettingsMainView).visibility)

            act.findViewById<View>(R.id.llGroupPeripheral)
                .findViewWithTag<View>(SettingsUiBuilder.TAG_ROW_POINTER_MODE)
                .performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, act.findViewById<View>(R.id.flSheetBackdrop).visibility)
            outDir?.let { renderViewPng(act.window.decorView, File(it, "06_app_sheet_pointer_light.png"), 1080, 2340) }
        }

        var stopTriggered = false
        var handoffCompleted = false
        var returnedToApp = false
        var retriedVoice = false
        var dismissed = false
        val capActions = CapsuleActions(
            onHardStop = { stopTriggered = true },
            onResumeAfterStop = {},
            onCompleteHandoff = { handoffCompleted = true },
            onReturnToApp = { returnedToApp = true },
            onRetryVoiceAnswer = { retriedVoice = true },
            onDismiss = { dismissed = true },
        )

        val runningCap = renderSimulatedThirdPartyWithCapsule(
            app,
            LiveSessionState(
                activeGoal = "点一份麦当劳套餐",
                displayGoal = "点一份麦当劳套餐",
                phase = CapsulePhase.RUNNING,
                stepText = "搜索“麦当劳”…",
                stepsCompleted = 2,
            ),
            capActions,
            outDir?.let { File(it, "07_app_capsule_running.png") },
        )
        assertTrue(
            "运行态悬浮胶囊必须紧凑贴边，不能撑满屏幕: width=${runningCap.measuredWidth}",
            runningCap.measuredWidth in 1..(1080 * 78 / 100),
        )
        runningCap.findViewWithTag<View>(EdgeCapsuleViewBuilder.TAG_STOP_BTN).performClick()
        assertTrue(stopTriggered)

        val askingCap = renderSimulatedThirdPartyWithCapsule(
            app,
            LiveSessionState(
                activeGoal = "点一份麦当劳套餐",
                displayGoal = "点一份麦当劳套餐",
                phase = CapsulePhase.ASKING,
                pendingQuestion = "搜到 2 家分店，选哪家？",
                voiceListening = true,
            ),
            capActions,
            outDir?.let { File(it, "08_app_capsule_asking.png") },
        )
        assertTrue(
            "追问态悬浮胶囊必须紧凑贴边，不能撑满屏幕: width=${askingCap.measuredWidth}",
            askingCap.measuredWidth in 1..(1080 * 78 / 100),
        )

        val askingTimedOutCap = renderSimulatedThirdPartyWithCapsule(
            app,
            LiveSessionState(
                activeGoal = "点一份麦当劳套餐",
                displayGoal = "点一份麦当劳套餐",
                phase = CapsulePhase.ASKING,
                pendingQuestion = "搜到 2 家分店，选哪家？",
                voiceListening = false,
            ),
            capActions,
            null,
        )
        askingTimedOutCap.findViewWithTag<View>(EdgeCapsuleViewBuilder.TAG_VOICE_ANSWER_BTN).performClick()
        assertTrue(retriedVoice)

        val handoffCap = renderSimulatedThirdPartyWithCapsule(
            app,
            LiveSessionState(
                activeGoal = "点一份麦当劳套餐",
                displayGoal = "点一份麦当劳套餐",
                phase = CapsulePhase.HANDOFF,
                handoffReason = "请本人支付",
            ),
            capActions,
            outDir?.let { File(it, "09_app_capsule_handoff.png") },
        )
        assertTrue(
            "停手接管悬浮胶囊必须紧凑贴边，不能撑满屏幕: width=${handoffCap.measuredWidth}",
            handoffCap.measuredWidth in 1..(1080 * 78 / 100),
        )
        handoffCap.findViewWithTag<View>(EdgeCapsuleViewBuilder.TAG_HANDOFF_DONE_BTN).performClick()
        handoffCap.findViewWithTag<View>(EdgeCapsuleViewBuilder.TAG_RETURN_APP_BTN).performClick()
        handoffCap.findViewWithTag<View>(EdgeCapsuleViewBuilder.TAG_DISMISS_BTN).performClick()
        assertTrue(handoffCompleted)
        assertTrue(returnedToApp)
        assertTrue(dismissed)

        var vlmTurn = 0
        val askDoneLatch = CountDownLatch(1)
        val finishDoneLatch = CountDownLatch(1)
        val capturedGoals = CopyOnWriteArrayList<String>()
        StandaloneAgentHost.testVlmHttpClient = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val reqBody = okio.Buffer().also { chain.request().body?.writeTo(it) }.readUtf8()
            capturedGoals += reqBody
            vlmTurn += 1
            val decisionJson = if (vlmTurn == 1) {
                JSONObject()
                    .put("frame_seq", 1)
                    .put("ask_user", "搜到南区店和高新店，选哪家？")
            } else {
                JSONObject()
                    .put("frame_seq", 1)
                    .put("action", JSONObject().put("type", "finish"))
                    .put("reply", "已为你选定南区店套餐并加购")
                    .put("notes", JSONArray().put("板烧鸡腿堡三件套：¥29.9"))
            }
            val respJson = JSONObject().put(
                "choices",
                JSONArray().put(
                    JSONObject().put(
                        "message",
                        JSONObject().put("role", "assistant").put("content", decisionJson.toString()),
                    )
                ),
            )
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(respJson.toString().toResponseBody("application/json".toMediaType()))
                .build()
        }).build()

        Robolectric.buildActivity(MainActivity::class.java).setup().use { ctrl ->
            val act = ctrl.get()
            val input = act.findViewById<EditText>(R.id.etChatInput)
            val sendBtn = act.findViewById<Button>(R.id.btnSendTask)

            input.setText("打开欧宝测试选购套餐")
            sendBtn.performClick()

            val t1Deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
            while (StandaloneAgentHost.sessionState.value.phase != CapsulePhase.ASKING && System.nanoTime() < t1Deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            if (StandaloneAgentHost.sessionState.value.phase == CapsulePhase.ASKING) askDoneLatch.countDown()
            assertEquals(0L, askDoneLatch.count)

            input.setText("南区店")
            sendBtn.performClick()

            val t2Deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
            while (
                store.loadRecords().none { it.reply.contains("已为你选定南区店套餐并加购") } &&
                System.nanoTime() < t2Deadline
            ) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            if (store.loadRecords().any { it.reply.contains("已为你选定南区店套餐并加购") }) {
                finishDoneLatch.countDown()
            }
            assertEquals(0L, finishDoneLatch.count)
            assertTrue(capturedGoals.last().contains("南区店"))
        }
    }

    @Test
    fun `top standby badge toggles standby, settings verifies vlm status, and clears history safely`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        MainActivity.secretStoreFactory = { secrets }
        AgentSettingsActivity.secretStoreFactory = { secrets }
        ThemePreferences.configStoreProvider = { ctx -> LocalAgentStore(ctx, secrets) }
        // t0177：种子全功能配置（等价存量升级缺字段语义），避免新鲜默认极简重定向干扰本用例
        LocalAgentStore(app, secrets).saveConfig(testAgentConfig(vlmBaseUrl = "", vlmApiKey = "", vlmModel = ""))
        MainActivity.ttsProbeFactory = { _, _ -> FakeTtsProbe() }

        val hid = RecordingHid()
        connectReadyEnvironment(app, secrets, hid)
        val store = LocalAgentStore(app, secrets)
        store.saveConfig(
            testAgentConfig(
                vlmBaseUrl = "https://api.example.com/v1",
                vlmApiKey = "shared-secret-key",
                vlmModel = "gpt-4o",
            )
        )
        store.append(
            TaskRecord(
                id = "t-clear-1",
                goal = "测试清空记录",
                status = LocalAgentRuntime.STATUS_FINISHED,
                reply = "完成",
                steps = 1,
                createdAtMs = 10_000L,
            ),
            nowMs = 10_000L,
        )

        Robolectric.buildActivity(MainActivity::class.java).setup().use { ctrl ->
            shadowOf(Looper.getMainLooper()).idle()
            val act = ctrl.get()
            val badgeText = act.findViewById<TextView>(R.id.tvStandbyBadgeText)
            assertEquals("开启待命", badgeText.text.toString())
            act.findViewById<View>(R.id.btnStandbyBadge).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(StandbyMode.STANDALONE, ObotAccessibilityService.state.value.standbyMode)
            assertEquals("闭眼待命", badgeText.text.toString())
        }

        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { ctrl ->
            shadowOf(Looper.getMainLooper()).idle()
            val act = ctrl.get()
            val modelRow = act.findViewById<View>(R.id.llGroupModel)
                .findViewWithTag<View>(SettingsUiBuilder.TAG_ROW_MODEL_KEYS)
            assertTrue("VLM 已配置时应展示当前模型", collectTexts(modelRow).contains("1 个模型 · 当前 gpt-4o"))

            modelRow.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            act.closeSheet()

            val clearRow = act.findViewById<View>(R.id.llGroupDataRows)
                .findViewWithTag<View>(SettingsUiBuilder.TAG_ROW_CLEAR_HISTORY)
            assertTrue(collectTexts(clearRow).contains("1 条"))
            clearRow.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (store.loadRecords().isNotEmpty() && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("清空对话记录后列表应为空", store.loadRecords().isEmpty())
            assertEquals("shared-secret-key", store.loadConfig().activeVlmProfile()!!.apiKey)
            assertFalse(collectTexts(act.findViewById(R.id.llGroupDataRows)).contains("1 条"))
        }
    }

    private fun collectTexts(view: View): String {
        val sb = StringBuilder()
        if (view is TextView) sb.append(view.text).append(' ')
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) sb.append(collectTexts(view.getChildAt(i)))
        }
        return sb.toString()
    }

    private fun renderSimulatedThirdPartyWithCapsule(
        context: Context,
        session: LiveSessionState,
        actions: CapsuleActions,
        outFile: File?,
    ): View {
        val screen = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#F5F5F5"))
        }
        val fakeHeader = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#FFD100"))
            val d = context.resources.displayMetrics.density
            setPadding((16 * d).toInt(), (42 * d).toInt(), (16 * d).toInt(), (14 * d).toInt())
            addView(
                TextView(context).apply {
                    text = "第三方外卖应用前台界面（欧宝已退至后台）"
                    textSize = 14f
                    setTextColor(Color.parseColor("#111827"))
                }
            )
        }
        screen.addView(
            fakeHeader,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            )
        )
        val capsule = EdgeCapsuleViewBuilder.createAndBind(context, session, actions)
        val density = context.resources.displayMetrics.density
        screen.addView(
            capsule,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                topMargin = (112 * density).toInt()
                marginEnd = (8 * density).toInt()
            }
        )
        if (outFile != null) {
            renderViewPng(screen, outFile, 1080, 2340)
        } else {
            val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(2340, View.MeasureSpec.EXACTLY)
            screen.measure(wSpec, hSpec)
            screen.layout(0, 0, 1080, 2340)
        }
        return capsule
    }

    private fun renderViewPng(view: View, file: File, widthPx: Int, heightPx: Int) {
        val wSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        view.measure(wSpec, hSpec)
        view.layout(0, 0, widthPx, heightPx)
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        view.draw(canvas)
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
    }
}
