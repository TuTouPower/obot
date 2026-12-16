package com.obot.app.ui

import com.obot.app.agent.testAgentConfig
import android.graphics.Rect
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.obot.app.R
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.Actuator
import com.obot.app.agent.AgentAction
import com.obot.app.agent.AgentFeedback
import com.obot.app.agent.AgentFrame
import com.obot.app.agent.AgentPackages
import com.obot.app.agent.AgentRunConfig
import com.obot.app.agent.CapsulePhase
import com.obot.app.agent.Decider
import com.obot.app.agent.ExecutionResult
import com.obot.app.agent.FrameSource
import com.obot.app.agent.HardStopController
import com.obot.app.agent.ObservationView
import com.obot.app.agent.RiskHandoffKind
import com.obot.app.agent.UiObserver
import com.obot.app.agent.UiSnapshot
import com.obot.app.agent.InMemorySecretStore
import com.obot.app.agent.LiveSessionState
import com.obot.app.agent.LocalAgentRuntime
import com.obot.app.agent.Decision
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.RunResult
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.agent.TaskRecord
import com.obot.app.bridge.BleVoiceGatt
import com.obot.app.service.ObotAccessibilityService
import com.obot.app.service.CapsuleActions
import com.obot.app.service.CaptureShotResult
import com.obot.app.service.EdgeCapsuleViewBuilder
import com.obot.app.service.ObservedNode
import com.obot.app.service.ObservedWindow
import com.obot.app.voice.StandaloneVoiceRuntime
import com.obot.app.voice.TtsEngine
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
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], qualifiers = "w390dp-h844dp-xxhdpi")
class TtsReplyVisibilityAndStopUiTest {
    private var service: ServiceController<ObotAccessibilityService>? = null

    private class ReadyTtsProbe : TtsHealthProbe {
        override fun isEngineReady(): Boolean = true
        override fun isChineseOfflineAvailable(): Boolean = true
        override fun speakTestPhrase(text: String, onDone: () -> Unit, onError: (String) -> Unit) = onDone()
        override fun shutdown() = Unit
    }

    @Before
    fun setUp() {
        StandaloneAgentHost.resetForTest()
    }

    @After
    fun tearDown() {
        MainActivity.secretStoreFactory = null
        MainActivity.ttsProbeFactory = null
        ObotAccessibilityService.instance?.stopSharing()
        service?.destroy()
        StandaloneAgentHost.resetForTest()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun attachReadyAccessibilityService() {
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
                            label = "首页",
                            bounds = Rect(100, 200, 400, 320),
                            clickable = true,
                            editable = false,
                            password = false,
                        )
                    ),
                )
            )
        }
    }

    @Test
    fun `persists reply and refreshes chat stream before TTS starts and allows stopping speech in app`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        MainActivity.secretStoreFactory = { secrets }
        MainActivity.ttsProbeFactory = { _, _ -> ReadyTtsProbe() }
        attachReadyAccessibilityService()

        val store = LocalAgentStore(app, secrets)
        store.saveConfig(
            testAgentConfig(
                vlmBaseUrl = "https://vlm.example.com",
                vlmApiKey = "vlm-secret",
                vlmModel = "gpt-4o",
            )
        )

        val expectedReply = "今天晴朗，气温 22 度，适合户外散步。"
        StandaloneAgentHost.testVlmHttpClient = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val decisionJson = JSONObject()
                .put("frame_seq", 1)
                .put("action", JSONObject().put("type", "finish"))
                .put("reply", expectedReply)
            val body = JSONObject().put(
                "choices",
                JSONArray().put(
                    JSONObject().put(
                        "message",
                        JSONObject().put("role", "assistant").put("content", decisionJson.toString()),
                    )
                ),
            ).toString()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }).build()

        val voiceCommands = CopyOnWriteArrayList<Byte>()
        val ttsStartedLatch = CountDownLatch(1)
        val stopCalls = AtomicInteger(0)
        var recordsAtSpeakStart: List<TaskRecord> = emptyList()
        var versionAtSpeakStart = 0L
        var phaseAtSpeakStart: CapsulePhase? = null

        val holdingTts = object : TtsEngine {
            override fun speak(text: String, onDone: () -> Unit, onError: (String) -> Unit) {
                recordsAtSpeakStart = store.loadRecords()
                versionAtSpeakStart = StandaloneAgentHost.recordVersion.value
                phaseAtSpeakStart = StandaloneAgentHost.sessionState.value.phase
                ttsStartedLatch.countDown()
                // 保持播报进行中，不立即回调 onDone，模拟长语音播报期间的用户观察与中途打断
            }

            override fun stop() {
                stopCalls.incrementAndGet()
            }

            override fun chineseOfflineAvailable(): Boolean = true
        }

        val voiceRuntime = StandaloneVoiceRuntime(
            context = app,
            transportProvider = { null },
            runGoal = { RunResult(LocalAgentRuntime.STATUS_FINISHED, 0) },
            onHardStop = { StandaloneAgentHost.hardStop() },
            ttsEngine = holdingTts,
            writeVoiceControl = { cmd ->
                voiceCommands += cmd
                true
            },
            tailGuardMs = 0L,
        )
        StandaloneAgentHost.installTestVoiceRuntime(voiceRuntime)

        Robolectric.buildActivity(MainActivity::class.java).setup().use { ctrl ->
            shadowOf(Looper.getMainLooper()).idle()
            val act = ctrl.get()

            StandaloneAgentHost.startGoal(app, "今天天气怎么样", store)
            assertTrue("应进入 TTS 播报阶段", ttsStartedLatch.await(3, TimeUnit.SECONDS))

            // 1) 验证 TTS 刚启动的瞬间，TaskRecord 已完成落盘且 recordVersion 已递增
            assertEquals("TTS 发声前聊天记录必须已持久化", 1, recordsAtSpeakStart.size)
            assertEquals(expectedReply, recordsAtSpeakStart.first().reply)
            assertTrue("TTS 发声前 recordVersion 必须已递增通知 UI", versionAtSpeakStart >= 1L)
            assertEquals(CapsulePhase.SPEAKING, phaseAtSpeakStart)

            // 2) 验证 TTS 仍在播报期间，App 聊天流已同步展示该条回复且呈现常驻停止播报入口
            val renderDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            val stream = act.findViewById<LinearLayout>(R.id.llChatStream)
            val speakingBar = act.findViewById<View>(R.id.llSpeakingBar)
            while (
                (!collectVisibleText(stream).contains(expectedReply) || speakingBar.visibility != View.VISIBLE) &&
                System.nanoTime() < renderDeadline
            ) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue("播报进行中聊天流必须已渲染最新回复气泡", collectVisibleText(stream).contains(expectedReply))
            assertEquals("播报进行中主页必须展示停止播报控制条", View.VISIBLE, speakingBar.visibility)
            assertNotNull(
                "聊天流底部也应提供停止语音播报按钮",
                stream.findViewWithTag<View>(ChatStreamRenderer.TAG_STOP_SPEAKING_BTN),
            )
            assertTrue(voiceCommands.contains(BleVoiceGatt.CMD_MUTE))

            // 3) 点击主页「停止播报」立即打断 TTS、释放外设静音，且已完成记录保持完好不变成已急停
            act.findViewById<View>(R.id.btnStopSpeaking).performClick()
            val unmuteDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!voiceCommands.contains(BleVoiceGatt.CMD_UNMUTE) && System.nanoTime() < unmuteDeadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue("点击停止播报必须调用 TTS stop()", stopCalls.get() >= 1)
            assertTrue("点击停止播报必须解除外设静音", voiceCommands.contains(BleVoiceGatt.CMD_UNMUTE))
            assertEquals(CapsulePhase.HIDDEN, StandaloneAgentHost.sessionState.value.phase)
            assertFalse(StandaloneAgentHost.sessionState.value.speaking)
            assertEquals(View.GONE, speakingBar.visibility)
            assertEquals(LocalAgentRuntime.STATUS_FINISHED, store.loadRecords().single().status)
            assertTrue(collectVisibleText(stream).contains(expectedReply))
        }
    }

    @Test
    fun `edge capsule renders compact speaking state and interrupts speech across speaking asking and handoff phases`() {
        val app = RuntimeEnvironment.getApplication()
        var stopSpeakingClicks = 0
        var returnClicks = 0
        val actions = CapsuleActions(
            onHardStop = {},
            onStopSpeaking = { stopSpeakingClicks++ },
            onResumeAfterStop = {},
            onCompleteHandoff = {},
            onReturnToApp = { returnClicks++ },
        )

        // 1) 纯播报态（SPEAKING）跨应用悬浮胶囊
        val speakingCapsule = measureCapsuleOnScreen(
            app,
            LiveSessionState(
                phase = CapsulePhase.SPEAKING,
                stepText = "已为你整理好三家店铺优惠对比，京东秒送最划算",
                speaking = true,
                speakingText = "已为你整理好三家店铺优惠对比，京东秒送最划算",
            ),
            actions,
        )
        assertEquals(View.VISIBLE, speakingCapsule.visibility)
        assertTrue(
            "播报态悬浮胶囊必须紧凑贴边: width=${speakingCapsule.measuredWidth}",
            speakingCapsule.measuredWidth in 1..(1080 * 78 / 100),
        )
        assertTrue(
            speakingCapsule.findViewWithTag<TextView>(EdgeCapsuleViewBuilder.TAG_MAIN_TEXT)
                .text.toString().contains("🔊"),
        )
        speakingCapsule.findViewWithTag<View>(EdgeCapsuleViewBuilder.TAG_STOP_SPEAKING_BTN).performClick()
        speakingCapsule.findViewWithTag<View>(EdgeCapsuleViewBuilder.TAG_RETURN_APP_BTN).performClick()
        assertEquals(1, stopSpeakingClicks)
        assertEquals(1, returnClicks)

        // 2) 追问播报中（ASKING + speaking=true）与风险停手播报中（HANDOFF + speaking=true）均提供停止播报入口
        val askingSpeakingCapsule = measureCapsuleOnScreen(
            app,
            LiveSessionState(
                phase = CapsulePhase.ASKING,
                pendingQuestion = "找到两家同名门店，选哪一家？",
                speaking = true,
                speakingText = "找到两家同名门店，选哪一家？",
            ),
            actions,
        )
        askingSpeakingCapsule.findViewWithTag<View>(EdgeCapsuleViewBuilder.TAG_STOP_SPEAKING_BTN).performClick()
        assertEquals(2, stopSpeakingClicks)

        val handoffSpeakingCapsule = measureCapsuleOnScreen(
            app,
            LiveSessionState(
                phase = CapsulePhase.HANDOFF,
                handoffReason = "检测到支付密码框",
                speaking = true,
                speakingText = "检测到支付密码框，已暂停，请本人操作",
            ),
            actions,
        )
        handoffSpeakingCapsule.findViewWithTag<View>(EdgeCapsuleViewBuilder.TAG_STOP_SPEAKING_BTN).performClick()
        assertEquals(3, stopSpeakingClicks)

        // 3) 常规待支付交接与真实安全风险采用分级标题
        val confirmHandoffCapsule = measureCapsuleOnScreen(
            app,
            LiveSessionState(
                phase = CapsulePhase.HANDOFF,
                handoffKind = com.obot.app.agent.RiskHandoffKind.CONFIRM,
                handoffReason = "已选好热奶茶，请确认付款",
            ),
            actions,
        )
        assertTrue(
            collectVisibleText(confirmHandoffCapsule).contains("待本人确认"),
        )
        assertFalse(
            collectVisibleText(confirmHandoffCapsule).contains("安全风险"),
        )

        val safetyHandoffCapsule = measureCapsuleOnScreen(
            app,
            LiveSessionState(
                phase = CapsulePhase.HANDOFF,
                handoffKind = com.obot.app.agent.RiskHandoffKind.SAFETY,
                handoffReason = "检测到密码输入框",
            ),
            actions,
        )
        assertTrue(
            collectVisibleText(safetyHandoffCapsule).contains("安全风险"),
        )
        assertTrue(
            collectVisibleText(safetyHandoffCapsule).contains("密码"),
        )
    }

    @Test
    fun `running capsule stop button is labelled stop and triggers hard stop`() {
        val app = RuntimeEnvironment.getApplication()
        var stopClicks = 0
        val capsule = measureCapsuleOnScreen(
            app,
            LiveSessionState(
                phase = CapsulePhase.RUNNING,
                stepText = "正在执行操控",
            ),
            CapsuleActions(
                onHardStop = { stopClicks++ },
                onStopSpeaking = {},
                onResumeAfterStop = {},
                onCompleteHandoff = {},
                onReturnToApp = {},
            ),
        )
        val stopButton = capsule.findViewWithTag<TextView>(EdgeCapsuleViewBuilder.TAG_STOP_BTN)
        assertEquals("停止", stopButton.text.toString())
        assertEquals(
            android.graphics.Color.parseColor("#EF4444"),
            (stopButton.background as android.graphics.drawable.GradientDrawable).color?.defaultColor,
        )
        assertFalse(collectVisibleText(capsule).contains("急停"))
        stopButton.performClick()
        assertEquals(1, stopClicks)
    }

    @Test
    fun `host maps confirm run result reply into capsule handoff reason`() {
        val app = RuntimeEnvironment.getApplication()
        val reply = "已选好热奶茶并来到支付页，请本人核对金额后完成付款"
        val frames = object : FrameSource {
            override fun latest(): AgentFrame = AgentFrame(1, "QUJD", "d1", 1)
            override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame =
                AgentFrame(seq + 1, "QUJD", "d${seq + 1}", seq + 1)
        }
        val executed = mutableListOf<AgentAction>()
        val runtime = com.obot.app.agent.LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 3, stuckThreshold = 2),
            frames = frames,
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot =
                    UiSnapshot(AgentPackages.TEST_APP, allowedPackage = true)
                override fun elements(): List<String> = emptyList()
            },
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ): Decision = Decision(
                    risk = true,
                    riskKind = RiskHandoffKind.CONFIRM,
                    reply = reply,
                    thought = "已到收银台",
                    frameSeq = frame.seq,
                )
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction): ExecutionResult {
                    executed += action
                    return ExecutionResult(true)
                }
                override fun releaseAll() = Unit
            },
            feedback = object : AgentFeedback {
                override fun notify(message: String) = Unit
            },
            stop = HardStopController(),
        )
        val result = runtime.run("点一杯热奶茶")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, result.status)
        assertEquals(RiskHandoffKind.CONFIRM, result.handoffKind)
        assertEquals(reply, result.reply)
        assertTrue(executed.isEmpty())

        StandaloneAgentHost.applyTerminalSessionState(
            "点一杯热奶茶",
            "点一杯热奶茶",
            TaskRecord.SOURCE_TYPED,
            "",
            result,
            false,
        )
        val session = StandaloneAgentHost.sessionState.value
        assertEquals(CapsulePhase.HANDOFF, session.phase)
        assertEquals(RiskHandoffKind.CONFIRM, session.handoffKind)
        assertEquals("RunResult.reply 须链路到 LiveSessionState.handoffReason", reply, session.handoffReason)

        val capsule = EdgeCapsuleViewBuilder.createAndBind(
            app,
            session,
            CapsuleActions(
                onHardStop = {},
                onResumeAfterStop = {},
                onCompleteHandoff = {},
                onReturnToApp = {},
            ),
        )
        val title = capsule.findViewWithTag<TextView>(EdgeCapsuleViewBuilder.TAG_MAIN_TEXT).text.toString()
        assertTrue("CONFIRM 胶囊标题须包含模型 reply: $title", title.contains(reply))
        assertTrue("CONFIRM 胶囊标题须展示待本人确认: $title", title.contains("待本人确认"))
        assertFalse("CONFIRM 胶囊不得展示安全风险标题: $title", title.contains("安全风险"))
    }

    private fun measureCapsuleOnScreen(
        context: android.content.Context,
        state: LiveSessionState,
        actions: CapsuleActions,
    ): View {
        val screen = FrameLayout(context)
        val capsule = EdgeCapsuleViewBuilder.createAndBind(context, state, actions)
        screen.addView(
            capsule,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            )
        )
        screen.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2340, View.MeasureSpec.EXACTLY),
        )
        screen.layout(0, 0, 1080, 2340)
        return capsule
    }

    private fun collectVisibleText(root: View): String {
        val sb = StringBuilder()
        fun visit(v: View) {
            if (v.visibility != View.VISIBLE) return
            if (v is TextView) sb.append(v.text).append('\n')
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) visit(v.getChildAt(i))
            }
        }
        visit(root)
        return sb.toString()
    }
}
