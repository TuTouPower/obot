package com.obot.app.voice

import com.obot.app.agent.Actuator
import com.obot.app.agent.AgentAction
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.AgentFrame
import com.obot.app.agent.AgentPackages
import com.obot.app.agent.AgentRunConfig
import com.obot.app.agent.AgentScopeMode
import com.obot.app.agent.Decider
import com.obot.app.agent.Decision
import com.obot.app.agent.ExecutionResult
import com.obot.app.agent.FeedbackCategory
import com.obot.app.agent.FrameSource
import com.obot.app.agent.HardStopController
import com.obot.app.agent.VoiceSourceMode
import com.obot.app.bridge.HidMicState
import com.obot.app.bridge.PeripheralControlEvent
import com.obot.app.agent.LocalAgentRuntime
import com.obot.app.agent.ObservationView
import com.obot.app.agent.RunResult
import com.obot.app.agent.UiObserver
import com.obot.app.agent.UiSnapshot
import com.obot.app.agent.LaunchUriPolicy
import com.obot.app.bridge.BleVoiceGatt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class VoiceDialogCoordinatorTest {

    private class FakeTts(private val notifyCancelOnStop: Boolean = false) : TtsEngine {
        var available = true
        val spoken = CopyOnWriteArrayList<String>()
        private var done: (() -> Unit)? = null
        private var error: ((String) -> Unit)? = null
        var stoppedCount = 0

        override fun speak(text: String, onDone: () -> Unit, onError: (String) -> Unit) {
            spoken += text
            done = onDone
            error = onError
        }

        override fun stop() {
            stoppedCount++
            val prevErr = error
            done = null
            error = null
            if (notifyCancelOnStop) prevErr?.invoke("播报已取消")
        }

        override fun chineseOfflineAvailable(): Boolean = available

        fun finishLast() {
            val cb = done
            done = null
            error = null
            cb?.invoke()
        }
    }

    private class FakeVoiceControl(var allowListen: Boolean = true) : PeripheralVoiceControl {
        val events = CopyOnWriteArrayList<String>()
        override fun setMuted(muted: Boolean): Boolean {
            events += if (muted) "mute" else "unmute"
            return true
        }

        override fun openFollowUpListen(): Boolean {
            events += if (allowListen) "listen" else "listen_denied"
            return allowListen
        }
    }

    private class ManualScheduler {
        data class Entry(val delayMs: Long, val task: () -> Unit, var cancelled: Boolean = false)
        val entries = mutableListOf<Entry>()

        fun schedule(delayMs: Long, block: () -> Unit): () -> Unit {
            val entry = Entry(delayMs, block)
            entries += entry
            return { entry.cancelled = true }
        }

        fun runAll() {
            val snapshot = entries.toList()
            entries.clear()
            snapshot.filter { !it.cancelled }.forEach { it.task() }
        }
    }

    private fun buildPacket(flags: Int, seq: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val out = ByteArray(8 + payload.size)
        out[0] = 'A'.code.toByte()
        out[1] = 'F'.code.toByte()
        out[2] = 1
        out[3] = flags.toByte()
        out[4] = (seq and 0xFF).toByte()
        out[5] = ((seq shr 8) and 0xFF).toByte()
        out[6] = (payload.size and 0xFF).toByte()
        out[7] = ((payload.size shr 8) and 0xFF).toByte()
        payload.copyInto(out, 8)
        return out
    }

    private fun simpleFrames(): FrameSource = object : FrameSource {
        var seq = 1L
        override fun latest(): AgentFrame = AgentFrame(seq, "b64", "d$seq", seq)
        override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame {
            this.seq = seq + 1
            return AgentFrame(this.seq, "b64", "d${this.seq}", this.seq)
        }
    }

    @Test
    fun `daily mode executes regular third-party apps while pausing on risk, and dev-test blocks third-party apps before action dispatch`() {
        val defaults = AgentConfig()
        assertEquals(AgentScopeMode.DAILY, defaults.scopeMode)
        assertFalse(defaults.announceSteps)
        assertTrue(AgentPackages.isPackageAllowed("com.tencent.mm", AgentScopeMode.DAILY))
        assertFalse(AgentPackages.isPackageAllowed("com.tencent.mm", AgentScopeMode.DEV_TEST))
        assertTrue(LaunchUriPolicy.isDangerousScheme(LaunchUriPolicy.schemeOf("tel:10086")))
        assertTrue(LaunchUriPolicy.isDangerousScheme(LaunchUriPolicy.schemeOf("file:///tmp/x")))

        // 1) 日常模式：前台为常规第三方应用时经真实 LocalAgentRuntime 正常规划并执行动作
        val dailyActions = mutableListOf<AgentAction>()
        val dailyDecisions = ArrayDeque(
            listOf(
                Decision(action = AgentAction.Tap(300, 400), thought = "点击聊天项"),
                Decision(action = AgentAction.Finish, reply = "日常任务完成"),
            )
        )
        val dailyRuntime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 4, stuckThreshold = 2),
            frames = simpleFrames(),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(
                    foregroundPackage = "com.tencent.mm",
                    allowedPackage = AgentPackages.isPackageAllowed("com.tencent.mm", AgentScopeMode.DAILY),
                )
                override fun elements(): List<String> = emptyList()
            },
            decider = object : Decider {
                override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision =
                    dailyDecisions.removeFirst().copy(frameSeq = frame.seq)
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction): ExecutionResult {
                    dailyActions += action
                    return ExecutionResult(true)
                }
                override fun releaseAll() = Unit
            },
            feedback = object : com.obot.app.agent.AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        )
        val dailyOk = dailyRuntime.run("查看消息")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, dailyOk.status)
        assertEquals(listOf<AgentAction>(AgentAction.Tap(300, 400)), dailyActions)

        // 2) 日常模式遇到锁屏、防截屏、密码框、高风险词仍立即暂停且零动作下发
        val riskCases = listOf(
            UiSnapshot("com.tencent.mm", locked = true, allowedPackage = true) to AgentAction.Tap(100, 100),
            UiSnapshot("com.tencent.mm", secureFrame = true, allowedPackage = true) to AgentAction.Tap(100, 100),
            UiSnapshot("com.tencent.mm", passwordField = true, allowedPackage = true) to AgentAction.Tap(100, 100),
            UiSnapshot("com.tencent.mm", allowedPackage = true) to AgentAction.Type("确认转账100元"),
        )
        for ((snap, action) in riskCases) {
            val emitted = mutableListOf<AgentAction>()
            val prompts = mutableListOf<String>()
            val res = LocalAgentRuntime(
                config = AgentRunConfig(maxSteps = 2, stuckThreshold = 2),
                frames = simpleFrames(),
                observer = object : UiObserver {
                    override fun snapshot(): UiSnapshot = snap
                    override fun elements(): List<String> = emptyList()
                },
                decider = object : Decider {
                    override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision =
                        Decision(action = action, frameSeq = frame.seq)
                },
                actuator = object : Actuator {
                    override fun execute(action: AgentAction): ExecutionResult {
                        emitted += action
                        return ExecutionResult(true)
                    }
                    override fun releaseAll() = Unit
                },
                feedback = object : com.obot.app.agent.AgentFeedback { override fun notify(message: String) { prompts += message } },
                stop = HardStopController(),
            ).run("高风险校验")
            assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, res.status)
            assertTrue("高风险不得下发任何动作", emitted.isEmpty())
            assertTrue("高风险必须提示本人接管", prompts.any { it.contains("请本人操作") })
        }

        // 3) 开发测试模式：前台切入第三方应用在动作下发前即被拦截（零动作下发）
        val devEmitted = mutableListOf<AgentAction>()
        val devBlocked = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 2, stuckThreshold = 2),
            frames = simpleFrames(),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(
                    foregroundPackage = "com.tencent.mm",
                    allowedPackage = AgentPackages.isPackageAllowed("com.tencent.mm", AgentScopeMode.DEV_TEST),
                )
                override fun elements(): List<String> = emptyList()
            },
            decider = object : Decider {
                override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision =
                    Decision(action = AgentAction.Tap(500, 500), frameSeq = frame.seq)
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction): ExecutionResult {
                    devEmitted += action
                    return ExecutionResult(true)
                }
                override fun releaseAll() = Unit
            },
            feedback = object : com.obot.app.agent.AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        ).run("开发模式拦截验证")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, devBlocked.status)
        assertTrue("开发测试模式不得向第三方应用下发动作", devEmitted.isEmpty())
    }

    @Test
    fun `step progress stays muted by default, speaks when enabled, and finish, blocked, risk and ask always speak with mute guard`() {
        val tts = FakeTts(notifyCancelOnStop = true)
        val voiceControl = FakeVoiceControl()
        val scheduler = ManualScheduler()
        val feedbackErrors = mutableListOf<String>()
        val speech = SpeechCoordinator(
            engine = tts,
            mute = voiceControl,
            feedback = object : VoiceFeedback { override fun notify(message: String) { feedbackErrors += message } },
            tailGuardMs = SpeechCoordinator.DEFAULT_TAIL_GUARD_MS,
            scheduleAfter = scheduler::schedule,
        )
        var announceSteps = false
        val feedback = FilteredVoiceFeedback(
            announceSteps = { announceSteps },
            speech = speech,
            onUiMessage = {},
            speakAskUser = false,
        )

        fun runTwoStepTask(execOk: Boolean = true, provideFrames: Boolean = true): RunResult {
            val frames = object : FrameSource {
                var seq = 1L
                override fun latest(): AgentFrame? = if (provideFrames) AgentFrame(seq, "b64", "d$seq", seq) else null
                override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame {
                    this.seq = seq + 1
                    return AgentFrame(this.seq, "b64", "d${this.seq}", this.seq)
                }
            }
            val script = ArrayDeque(
                listOf(
                    Decision(action = AgentAction.Tap(200, 300), thought = "点击按钮"),
                    Decision(action = AgentAction.Finish, reply = "全部完成了"),
                )
            )
            return LocalAgentRuntime(
                config = AgentRunConfig(maxSteps = 4, stuckThreshold = 2),
                frames = frames,
                observer = object : UiObserver {
                    override fun snapshot(): UiSnapshot = UiSnapshot(AgentPackages.TEST_APP, allowedPackage = true)
                    override fun elements(): List<String> = emptyList()
                },
                decider = object : Decider {
                    override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision =
                        script.removeFirst().copy(frameSeq = frame.seq)
                },
                actuator = object : Actuator {
                    override fun execute(action: AgentAction): ExecutionResult =
                        if (execOk) ExecutionResult(true) else ExecutionResult(false, "外设未连接")
                    override fun releaseAll() = Unit
                },
                feedback = feedback,
                stop = HardStopController(),
            ).run("执行两步任务")
        }

        // 1) 默认静音：仅播报最终完成，onDone 后等待 220ms 尾音窗才解除静音
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, runTwoStepTask().status)
        assertEquals(listOf("全部完成了"), tts.spoken.toList())
        assertEquals(listOf("mute"), voiceControl.events.toList())
        tts.finishLast()
        assertEquals(listOf("mute"), voiceControl.events.toList())
        assertEquals(SpeechCoordinator.DEFAULT_TAIL_GUARD_MS, scheduler.entries.last().delayMs)
        scheduler.runAll()
        assertEquals(listOf("mute", "unmute"), voiceControl.events.toList())

        // 2) 开启步骤播报：连续播报中间步骤 + 最终完成，抢占旧播报时不得误解静音或误报「播报失败」
        tts.spoken.clear()
        voiceControl.events.clear()
        announceSteps = true
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, runTwoStepTask().status)
        assertEquals(listOf("点击按钮", "全部完成了"), tts.spoken.toList())
        assertEquals("抢占播报期间静音不得短暂解除", listOf("mute"), voiceControl.events.toList())
        assertTrue("抢占旧播报不得误报错: $feedbackErrors", feedbackErrors.isEmpty())
        tts.finishLast()
        scheduler.runAll()
        assertEquals(listOf("mute", "unmute"), voiceControl.events.toList())

        // 3) 关闭步骤播报时：受阻（STATUS_BLOCKED_EXECUTION / STATUS_BLOCKED_STALE）与高风险均正常播报并维护静音恢复
        announceSteps = false
        tts.spoken.clear()
        voiceControl.events.clear()
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_EXECUTION, runTwoStepTask(execOk = false).status)
        assertEquals(listOf("任务受阻：外设未连接"), tts.spoken.toList())
        assertEquals(listOf("mute"), voiceControl.events.toList())
        tts.finishLast()
        scheduler.runAll()
        assertEquals(listOf("mute", "unmute"), voiceControl.events.toList())

        tts.spoken.clear()
        voiceControl.events.clear()
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_STALE, runTwoStepTask(provideFrames = false).status)
        assertEquals(listOf("任务受阻：无可用屏幕帧"), tts.spoken.toList())
        tts.finishLast()
        scheduler.runAll()
        assertEquals(listOf("mute", "unmute"), voiceControl.events.toList())

        tts.spoken.clear()
        voiceControl.events.clear()
        feedback.notify("检测到密码框，已暂停，请本人操作", FeedbackCategory.RISK_PAUSE)
        assertEquals(listOf("检测到密码框，已暂停，请本人操作"), tts.spoken.toList())
        tts.finishLast()
        scheduler.runAll()
        assertEquals(listOf("mute", "unmute"), voiceControl.events.toList())

        // 4) 生产 speakAskUser=false 时，FilteredVoiceFeedback 不重复抢播 ask_user，交由 VoiceDialogCoordinator 播报一次
        tts.spoken.clear()
        feedback.notify("请问发给谁？", FeedbackCategory.ASK_USER)
        assertTrue(tts.spoken.isEmpty())
    }

    @Test
    fun `manual API wait receives only the BLE capture started in its own turn`() {
        val voiceControl = FakeVoiceControl()
        val scheduler = ManualScheduler()
        val tracker = com.obot.app.agent.VoiceTranscriptTracker()
        val transcriptions = mutableListOf<String>()
        val coordinator = VoiceDialogCoordinator(
            speech = SpeechCoordinator(
                engine = FakeTts(), mute = voiceControl,
                feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
                scheduleAfter = scheduler::schedule,
            ),
            voiceControl = voiceControl,
            transcribePcm = { _, _ ->
                val text = "打开设置"
                transcriptions += text
                AsrResult.Success(text)
            },
            runGoal = { RunResult(LocalAgentRuntime.STATUS_FINISHED, 1) },
            onHardStop = {},
            asrExecutor = { it.run() },
            taskExecutor = { it.run() },
            scheduleFollowUpTimeout = scheduler::schedule,
            onTranscript = tracker::record,
        )
        val audio = ByteArray(10) { 0x11 }
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_START, 0))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_DATA, 1, audio))
        val outcome = tracker.awaitNext(1_000) { started ->
            if (!coordinator.openManualVoiceListen(started)) return@awaitNext false
            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_END, 2))
            assertTrue(transcriptions.isEmpty())
            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_START, 0))
            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_DATA, 1, audio))
            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_END, 2))
            true
        }
        val captured = (outcome as com.obot.app.agent.VoiceTranscriptOutcome.Captured).record
        assertEquals("打开设置", captured.text)
        assertEquals(captured, tracker.latest())
        assertEquals(listOf("打开设置"), transcriptions)
    }

    @Test
    fun `ask_user preserves multi-turn context across 2-3 turns, enforces max turns, and opens follow-up after 220ms tail guard`() {
        val tts = FakeTts()
        val voiceControl = FakeVoiceControl()
        val tailScheduler = ManualScheduler()
        val followUpScheduler = ManualScheduler()
        val speech = SpeechCoordinator(
            engine = tts,
            mute = voiceControl,
            feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
            tailGuardMs = SpeechCoordinator.DEFAULT_TAIL_GUARD_MS,
            scheduleAfter = tailScheduler::schedule,
        )
        val transcribedQueue = ArrayDeque(listOf("帮我发消息", "发给张三", "说晚上七点见"))
        val launchedGoals = mutableListOf<String>()
        val coordinator = VoiceDialogCoordinator(
            speech = speech,
            voiceControl = voiceControl,
            transcribePcm = { _, _ -> AsrResult.Success(transcribedQueue.removeFirst()) },
            runGoal = { goal ->
                launchedGoals += goal
                when (launchedGoals.size) {
                    1 -> RunResult(LocalAgentRuntime.STATUS_ASK_USER, 1, reply = "请问发给哪位联系人？")
                    2 -> RunResult(LocalAgentRuntime.STATUS_ASK_USER, 1, reply = "要发送什么内容？")
                    else -> RunResult(LocalAgentRuntime.STATUS_FINISHED, 2, reply = "已发给张三")
                }
            },
            onHardStop = {},
            scheduleFollowUpTimeout = followUpScheduler::schedule,
            asrExecutor = { it.run() },
            taskExecutor = { it.run() },
        )

        val adpcmChunk = ByteArray(10) { 0x11 }
        // 第 1 轮发起 -> 提问 1
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_START, 0))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_DATA, 1, adpcmChunk))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_END, 2))
        assertEquals(VoiceDialogState.SPEAKING_QUESTION, coordinator.state)
        tts.finishLast()
        assertEquals(listOf("mute"), voiceControl.events.toList())
        tailScheduler.runAll()
        assertEquals(listOf("mute", "unmute", "listen"), voiceControl.events.toList())
        assertEquals(VoiceDialogState.AWAITING_FOLLOW_UP, coordinator.state)

        // 第 2 轮回答「发给张三」 -> 提问 2
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_START, 0))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_DATA, 1, adpcmChunk))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_END, 2))
        tts.finishLast()
        tailScheduler.runAll()
        assertEquals(VoiceDialogState.AWAITING_FOLLOW_UP, coordinator.state)

        // 第 3 轮回答「说晚上七点见」 -> 必须同时保留第 1 轮「发给张三」与第 2 轮「说晚上七点见」上下文
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_START, 0))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_DATA, 1, adpcmChunk))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_END, 2))
        assertEquals(3, launchedGoals.size)
        assertTrue(launchedGoals[2].contains("帮我发消息"))
        assertTrue("第 2 次续答不得丢失首轮回答上下文", launchedGoals[2].contains("发给张三"))
        assertTrue(launchedGoals[2].contains("说晚上七点见"))
        assertEquals(VoiceDialogState.IDLE, coordinator.state)

        // 验证追问轮次上限（超过 maxFollowUpTurns=1 直接退出待命不再开麦）
        val capped = VoiceDialogCoordinator(
            speech = speech,
            voiceControl = voiceControl,
            transcribePcm = { _, _ -> AsrResult.Success("答复") },
            runGoal = { RunResult(LocalAgentRuntime.STATUS_ASK_USER, 0, reply = "继续问") },
            onHardStop = {},
            maxFollowUpTurns = 1,
            scheduleFollowUpTimeout = followUpScheduler::schedule,
            asrExecutor = { it.run() },
            taskExecutor = { it.run() },
        )
        capped.onGoalFinished("主任务", RunResult(LocalAgentRuntime.STATUS_ASK_USER, 0, reply = "问1"))
        tts.finishLast()
        tailScheduler.runAll()
        assertEquals(VoiceDialogState.AWAITING_FOLLOW_UP, capped.state)
        capped.onGoalFinished("主任务", RunResult(LocalAgentRuntime.STATUS_ASK_USER, 0, reply = "问2"))
        assertEquals("超过追问轮次上限必须回 IDLE", VoiceDialogState.IDLE, capped.state)
    }

    @Test
    fun `voice cancel interrupts running task concurrently while blocked on taskExecutor`() {
        val tts = FakeTts()
        val voiceControl = FakeVoiceControl()
        val speech = SpeechCoordinator(
            engine = tts,
            mute = voiceControl,
            feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
        )
        val taskStarted = CountDownLatch(1)
        val hardStopTriggered = CountDownLatch(1)
        val releaseTask = CountDownLatch(1)
        val asrPool = Executors.newSingleThreadExecutor()
        val taskPool = Executors.newSingleThreadExecutor()
        val transcripts = ArrayDeque(listOf("执行长任务", "取消"))
        try {
            val coordinator = VoiceDialogCoordinator(
                speech = speech,
                voiceControl = voiceControl,
                transcribePcm = { _, _ -> AsrResult.Success(transcripts.removeFirst()) },
                runGoal = {
                    taskStarted.countDown()
                    releaseTask.await(3, TimeUnit.SECONDS)
                    RunResult(LocalAgentRuntime.STATUS_STOPPED, 1)
                },
                onHardStop = {
                    hardStopTriggered.countDown()
                    releaseTask.countDown()
                },
                asrExecutor = asrPool,
                taskExecutor = taskPool,
            )

            val adpcm = ByteArray(10) { 0x11 }
            // 第 1 句在 taskPool 阻塞执行
            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_START, 0))
            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_DATA, 1, adpcm))
            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_END, 2))
            assertTrue("长任务应已启动并占据 taskExecutor", taskStarted.await(2, TimeUnit.SECONDS))
            assertEquals(VoiceDialogState.RUNNING_TASK, coordinator.state)

            // 任务仍在运行中时，第 2 句「取消」经独立 asrExecutor 并发到达，必须立即触发硬急停
            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_START, 0))
            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_DATA, 1, adpcm))
            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_END, 2))
            assertTrue("运行中说出取消口令必须立即触发硬急停", hardStopTriggered.await(2, TimeUnit.SECONDS))
            assertEquals(VoiceDialogState.IDLE, coordinator.state)
        } finally {
            releaseTask.countDown()
            asrPool.shutdownNow()
            taskPool.shutdownNow()
        }
    }

    @Test
    fun `follow-up handles empty silence, lost FLAG_END watchdog, ASR exceptions, denied listen, and cancel during tail guard`() {
        val tts = FakeTts(notifyCancelOnStop = true)
        val voiceControl = FakeVoiceControl()
        val tailScheduler = ManualScheduler()
        val followUpScheduler = ManualScheduler()
        val speech = SpeechCoordinator(
            engine = tts,
            mute = voiceControl,
            feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
            tailGuardMs = SpeechCoordinator.DEFAULT_TAIL_GUARD_MS,
            scheduleAfter = tailScheduler::schedule,
        )
        var throwAsr = false
        val coordinator = VoiceDialogCoordinator(
            speech = speech,
            voiceControl = voiceControl,
            transcribePcm = { _, _ ->
                if (throwAsr) throw IllegalStateException("asr boom")
                AsrResult.Success("回答")
            },
            runGoal = { RunResult(LocalAgentRuntime.STATUS_FINISHED, 1) },
            onHardStop = {},
            scheduleFollowUpTimeout = followUpScheduler::schedule,
            asrExecutor = { it.run() },
            taskExecutor = { it.run() },
        )

        // 1) 硬件静音超时：收到 FLAG_START + FLAG_END（无数据帧）安静退回 IDLE
        coordinator.onGoalFinished("任务", RunResult(LocalAgentRuntime.STATUS_ASK_USER, 0, reply = "继续吗？"))
        tts.finishLast()
        tailScheduler.runAll()
        assertEquals(VoiceDialogState.AWAITING_FOLLOW_UP, coordinator.state)
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_START, 0))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_END, 1))
        assertEquals(VoiceDialogState.IDLE, coordinator.state)

        // 2) 收到 FLAG_START 但丢失 FLAG_END：看门狗定时器到期后自动清理退回 IDLE
        coordinator.onGoalFinished("任务", RunResult(LocalAgentRuntime.STATUS_ASK_USER, 0, reply = "继续吗？"))
        tts.finishLast()
        tailScheduler.runAll()
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_START, 0))
        assertEquals(VoiceDialogCoordinator.DEFAULT_CAPTURE_WATCHDOG_MS, followUpScheduler.entries.last().delayMs)
        followUpScheduler.runAll()
        assertEquals(VoiceDialogState.IDLE, coordinator.state)

        // 3) 续听期 ASR 抛未预期异常：安全复位至 IDLE 不滞留脏状态
        throwAsr = true
        coordinator.onGoalFinished("任务", RunResult(LocalAgentRuntime.STATUS_ASK_USER, 0, reply = "继续吗？"))
        tts.finishLast()
        tailScheduler.runAll()
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_START, 0))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_DATA, 1, ByteArray(10) { 0x11 }))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_END, 2))
        assertEquals(VoiceDialogState.IDLE, coordinator.state)
        throwAsr = false

        // 4) openFollowUpListen() 返回 false（外设未连或写失败）：安全退回 IDLE
        voiceControl.allowListen = false
        coordinator.onGoalFinished("任务", RunResult(LocalAgentRuntime.STATUS_ASK_USER, 0, reply = "继续吗？"))
        tts.finishLast()
        tailScheduler.runAll()
        assertEquals(VoiceDialogState.IDLE, coordinator.state)
        voiceControl.allowListen = true

        // 5) 220ms 尾音保护窗期间触发取消：立即解静音且不打开续听
        voiceControl.events.clear()
        var finishedResult: Boolean? = null
        assertTrue(speech.speak("请问确认吗？") { finishedResult = it })
        tts.finishLast()
        assertEquals(listOf("mute"), voiceControl.events.toList())
        speech.cancel()
        assertEquals(false, finishedResult)
        assertEquals(listOf("mute", "unmute"), voiceControl.events.toList())
        tailScheduler.runAll()
        assertEquals(listOf("mute", "unmute"), voiceControl.events.toList())
    }

    @Test
    fun `ble voice packet parser validates header magic, version, multi-byte seq, flags and length`() {
        val valid = buildPacket(BleVoiceGatt.FLAG_DATA, 0x0105, byteArrayOf(1, 2, 3, 4))
        val parsed = BleVoiceGatt.parseAudioPacket(valid)
        assertNotNull(parsed)
        assertEquals(BleVoiceGatt.FLAG_DATA, parsed!!.flags)
        assertEquals(261, parsed.seq)
        assertEquals(4, parsed.payload.size)

        assertNull(BleVoiceGatt.parseAudioPacket(byteArrayOf(0, 0, 0)))
        assertNull(BleVoiceGatt.parseAudioPacket(valid.copyOf().apply { this[0] = 'X'.code.toByte() }))
        assertNull(BleVoiceGatt.parseAudioPacket(valid.copyOf().apply { this[2] = 2 }))
        assertNull(BleVoiceGatt.parseAudioPacket(valid.copyOf().apply { this[6] = 99 }))
    }

    @Test
    fun `hard stop during actuator execution returns STATUS_STOPPED without blocked error speech`() {
        val stop = HardStopController()
        val notices = CopyOnWriteArrayList<String>()
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 3, stuckThreshold = 2),
            frames = simpleFrames(),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(AgentPackages.TEST_APP, allowedPackage = true)
                override fun elements(): List<String> = emptyList()
            },
            decider = object : Decider {
                override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision =
                    Decision(action = AgentAction.Wait(500), thought = "等待界面刷新", frameSeq = frame.seq)
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction): ExecutionResult {
                    stop.trigger()
                    return ExecutionResult(false, "已急停")
                }
                override fun releaseAll() = Unit
            },
            feedback = object : com.obot.app.agent.AgentFeedback {
                override fun notify(message: String) { notices += message }
            },
            stop = stop,
        )

        val result = runtime.run("等待并执行")
        assertEquals(LocalAgentRuntime.STATUS_STOPPED, result.status)
        assertTrue("动作执行中急停不得误报任务受阻: $notices", notices.none { it.contains("任务受阻") })
    }

    @Test
    fun `cancelAll during blocking ASR discards stale transcript and never starts runGoal`() {
        val tts = FakeTts()
        val voiceControl = FakeVoiceControl()
        val speech = SpeechCoordinator(
            engine = tts,
            mute = voiceControl,
            feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
        )
        val asrEntered = CountDownLatch(1)
        val releaseAsr = CountDownLatch(1)
        val asrDone = CountDownLatch(1)
        val launchedGoals = CopyOnWriteArrayList<String>()
        val asrPool = Executors.newSingleThreadExecutor()
        val taskPool = Executors.newSingleThreadExecutor()
        try {
            val coordinator = VoiceDialogCoordinator(
                speech = speech,
                voiceControl = voiceControl,
                transcribePcm = { _, _ ->
                    asrEntered.countDown()
                    releaseAsr.await(3, TimeUnit.SECONDS)
                    try {
                        AsrResult.Success("打开测试应用")
                    } finally {
                        asrDone.countDown()
                    }
                },
                runGoal = { goal ->
                    launchedGoals += goal
                    RunResult(LocalAgentRuntime.STATUS_FINISHED, 1)
                },
                onHardStop = {},
                asrExecutor = asrPool,
                taskExecutor = taskPool,
            )

            val adpcm = ByteArray(10) { 0x11 }
            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_START, 0))
            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_DATA, 1, adpcm))
            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_END, 2))
            assertTrue("ASR 应已进入阻塞请求", asrEntered.await(2, TimeUnit.SECONDS))

            coordinator.cancelAll()
            assertEquals(VoiceDialogState.IDLE, coordinator.state)
            releaseAsr.countDown()
            assertTrue(asrDone.await(2, TimeUnit.SECONDS))
            // 等待 asrExecutor 和 taskExecutor 排空，确认未补发旧任务
            asrPool.submit {}.get(2, TimeUnit.SECONDS)
            taskPool.submit {}.get(2, TimeUnit.SECONDS)

            assertTrue("ASR 在途被 cancelAll 后不得派发旧转写任务: $launchedGoals", launchedGoals.isEmpty())
            assertEquals(VoiceDialogState.IDLE, coordinator.state)
        } finally {
            releaseAsr.countDown()
            asrPool.shutdownNow()
            taskPool.shutdownNow()
        }
    }

    @Test
    fun `follow-up cancels on spoken cancel keyword and times out cleanly after 8s with zero audio packets`() {
        val tts = FakeTts()
        val voiceControl = FakeVoiceControl()
        val tailScheduler = ManualScheduler()
        val followUpScheduler = ManualScheduler()
        val speech = SpeechCoordinator(
            engine = tts,
            mute = voiceControl,
            feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
            tailGuardMs = SpeechCoordinator.DEFAULT_TAIL_GUARD_MS,
            scheduleAfter = tailScheduler::schedule,
        )
        val launchedGoals = CopyOnWriteArrayList<String>()
        val statuses = CopyOnWriteArrayList<String>()
        var hardStopCount = 0
        val transcripts = ArrayDeque(listOf("取消", "算了"))
        val coordinator = VoiceDialogCoordinator(
            speech = speech,
            voiceControl = voiceControl,
            transcribePcm = { _, _ -> AsrResult.Success(transcripts.removeFirst()) },
            runGoal = { goal ->
                launchedGoals += goal
                RunResult(LocalAgentRuntime.STATUS_FINISHED, 1)
            },
            onHardStop = { hardStopCount++ },
            onStatus = { statuses += it },
            scheduleFollowUpTimeout = followUpScheduler::schedule,
            asrExecutor = { it.run() },
            taskExecutor = { it.run() },
        )

        // 1) AWAITING_FOLLOW_UP 状态下说出「取消」与「算了」：触发硬急停、不启动 runGoal、回到 IDLE
        val adpcm = ByteArray(10) { 0x11 }
        repeat(2) { idx ->
            coordinator.onGoalFinished("主任务", RunResult(LocalAgentRuntime.STATUS_ASK_USER, 0, reply = "要继续吗？"))
            tts.finishLast()
            tailScheduler.runAll()
            assertEquals(VoiceDialogState.AWAITING_FOLLOW_UP, coordinator.state)

            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_START, 0))
            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_DATA, 1, adpcm))
            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_END, 2))
            assertEquals(idx + 1, hardStopCount)
            assertEquals(VoiceDialogState.IDLE, coordinator.state)
            assertTrue("续听口令取消不得调用 runGoal", launchedGoals.isEmpty())
        }

        // 2) DEFAULT_FOLLOW_UP_TIMEOUT_MS (8000ms) 无任何音频包到达：安静退回 IDLE，不报错、不调用 runGoal
        statuses.clear()
        tts.spoken.clear()
        coordinator.onGoalFinished("主任务", RunResult(LocalAgentRuntime.STATUS_ASK_USER, 0, reply = "发给谁？"))
        tts.finishLast()
        tailScheduler.runAll()
        assertEquals(VoiceDialogState.AWAITING_FOLLOW_UP, coordinator.state)
        assertEquals(
            VoiceDialogCoordinator.DEFAULT_FOLLOW_UP_TIMEOUT_MS,
            followUpScheduler.entries.last().delayMs,
        )
        followUpScheduler.runAll()
        assertEquals(VoiceDialogState.IDLE, coordinator.state)
        assertTrue("8s 续听超时不得调用 runGoal", launchedGoals.isEmpty())
        assertTrue("8s 续听超时不得误报错误提示: $statuses", statuses.none { it.contains("失败") || it.contains("异常") })
    }

    @Test
    fun `cancelAll triggers active asr stop controller immediately during blocking ASR`() {
        val tts = FakeTts()
        val voiceControl = FakeVoiceControl()
        val speech = SpeechCoordinator(
            engine = tts,
            mute = voiceControl,
            feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
        )
        val asrEntered = CountDownLatch(1)
        val stopFired = CountDownLatch(1)
        val asrDone = CountDownLatch(1)
        val asrPool = Executors.newSingleThreadExecutor()
        val taskPool = Executors.newSingleThreadExecutor()
        try {
            val coordinator = VoiceDialogCoordinator(
                speech = speech,
                voiceControl = voiceControl,
                transcribePcm = { _, asrStop ->
                    asrStop.register { stopFired.countDown() }
                    asrEntered.countDown()
                    assertTrue("cancelAll 必须立即触发当前 ASR 停止控制器", stopFired.await(2, TimeUnit.SECONDS))
                    assertTrue(asrStop.isStopped())
                    try {
                        AsrResult.Failure(AsrError.LOAD_FAILED, "canceled")
                    } finally {
                        asrDone.countDown()
                    }
                },
                runGoal = { RunResult(LocalAgentRuntime.STATUS_FINISHED, 1) },
                onHardStop = {},
                asrExecutor = asrPool,
                taskExecutor = taskPool,
            )

            val adpcm = ByteArray(10) { 0x11 }
            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_START, 0))
            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_DATA, 1, adpcm))
            coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_END, 2))
            assertTrue(asrEntered.await(2, TimeUnit.SECONDS))

            coordinator.cancelAll()
            assertTrue(stopFired.await(2, TimeUnit.SECONDS))
            assertTrue(asrDone.await(2, TimeUnit.SECONDS))
            assertEquals(VoiceDialogState.IDLE, coordinator.state)
        } finally {
            asrPool.shutdownNow()
            taskPool.shutdownNow()
        }
    }

    @Test
    fun `reopenFollowUpListen restores follow-up context after timeout and emits accurate listening state transitions`() {
        val tts = FakeTts()
        val voiceControl = FakeVoiceControl()
        val tailScheduler = ManualScheduler()
        val followUpScheduler = ManualScheduler()
        val speech = SpeechCoordinator(
            engine = tts,
            mute = voiceControl,
            feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
            tailGuardMs = SpeechCoordinator.DEFAULT_TAIL_GUARD_MS,
            scheduleAfter = tailScheduler::schedule,
        )
        val listeningEvents = mutableListOf<Boolean>()
        val launchedGoals = mutableListOf<String>()
        val coordinator = VoiceDialogCoordinator(
            speech = speech,
            voiceControl = voiceControl,
            transcribePcm = { _, _ -> AsrResult.Success("南区店") },
            runGoal = { goal ->
                launchedGoals += goal
                RunResult(LocalAgentRuntime.STATUS_FINISHED, 1, reply = "已完成")
            },
            onHardStop = {},
            scheduleFollowUpTimeout = followUpScheduler::schedule,
            asrExecutor = { it.run() },
            taskExecutor = { it.run() },
            onFollowUpListeningChanged = { listeningEvents += it },
        )

        coordinator.onGoalFinished("点麦当劳套餐", RunResult(LocalAgentRuntime.STATUS_ASK_USER, 1, reply = "选哪家分店？"))
        tts.finishLast()
        tailScheduler.runAll()
        assertEquals(listOf(true), listeningEvents)

        followUpScheduler.runAll()
        assertEquals(listOf(true, false), listeningEvents)
        assertEquals(VoiceDialogState.IDLE, coordinator.state)

        assertTrue(coordinator.reopenFollowUpListen("点麦当劳套餐", "选哪家分店？"))
        assertEquals(listOf(true, false, true), listeningEvents)
        assertEquals(VoiceDialogState.AWAITING_FOLLOW_UP, coordinator.state)

        val adpcm = ByteArray(10) { 0x11 }
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_START, 0))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_DATA, 1, adpcm))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_END, 2))
        assertEquals(listOf(true, false, true, false, false), listeningEvents)
        assertEquals(1, launchedGoals.size)
        assertTrue(launchedGoals.single().contains("点麦当劳套餐"))
        assertTrue(launchedGoals.single().contains("选哪家分店？"))
        assertTrue(launchedGoals.single().contains("南区店"))
    }

    @Test
    fun `manual voice listen and silent or empty peripheral mic frames emit clear user feedback without crashing`() {
        val tts = FakeTts()
        val voiceControl = FakeVoiceControl()
        val followUpScheduler = ManualScheduler()
        val speech = SpeechCoordinator(
            engine = tts,
            mute = voiceControl,
            feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
        )
        val statuses = CopyOnWriteArrayList<String>()
        var asrCalls = 0
        val coordinator = VoiceDialogCoordinator(
            speech = speech,
            voiceControl = voiceControl,
            transcribePcm = { _, _ ->
                asrCalls++
                AsrResult.Success("不应触发")
            },
            runGoal = { RunResult(LocalAgentRuntime.STATUS_FINISHED, 1) },
            onHardStop = {},
            onStatus = { statuses += it },
            scheduleFollowUpTimeout = followUpScheduler::schedule,
            asrExecutor = { it.run() },
            taskExecutor = { it.run() },
        )

        // 1) 点击手动收音后外设麦克风无任何数据包到达，超时给出明确故障/检查提示
        assertTrue(coordinator.openManualVoiceListen())
        followUpScheduler.runAll()
        assertTrue("手动收音无音频超时应提示检查麦克风: $statuses", statuses.any { it.contains("未收到外设麦克风语音") })

        // 2) 外设麦克风未接好或硬件故障上传全零静音 ADPCM 帧：直接提示无有效声音且不浪费 ASR 请求
        statuses.clear()
        val silentZeroChunk = ByteArray(20) { 0x00 }
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_START, 0))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_DATA, 1, silentZeroChunk))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_END, 2))
        assertEquals(0, asrCalls)
        assertTrue("全零静音帧应提示未检测到有效声音: $statuses", statuses.any { it.contains("未检测到外设麦克风有效声音") })

        // 3) 主语音触发仅收到 FLAG_START + FLAG_END 空包：同样给出明确无有效声音提示
        statuses.clear()
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_START, 0))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_END, 1))
        assertTrue("空音频段应提示未检测到有效声音: $statuses", statuses.any { it.contains("未检测到外设麦克风有效声音") })
    }

    @Test
    fun `asr failure status includes http code or failure detail for diagnosis`() {
        val tts = FakeTts()
        val voiceControl = FakeVoiceControl()
        val speech = SpeechCoordinator(
            engine = tts,
            mute = voiceControl,
            feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
        )
        val statuses = CopyOnWriteArrayList<String>()
        val coordinator = VoiceDialogCoordinator(
            speech = speech,
            voiceControl = voiceControl,
            transcribePcm = { _, _ -> AsrResult.Failure(AsrError.LOAD_FAILED, "403 Cloudflare block") },
            runGoal = { RunResult(LocalAgentRuntime.STATUS_FINISHED, 1) },
            onHardStop = {},
            onStatus = { statuses += it },
            asrExecutor = { it.run() },
            taskExecutor = { it.run() },
        )
        val nonZeroAdpcm = ByteArray(10) { 0x11 }
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_START, 0))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_DATA, 1, nonZeroAdpcm))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_END, 2))
        assertTrue(
            "失败状态应透出具体 detail 以便定位根因: $statuses",
            statuses.any { it.contains("LOAD_FAILED") && it.contains("403 Cloudflare block") },
        )
        assertTrue(tts.spoken.contains("语音识别失败，请重试"))
    }


    private class FakePhoneMic(
        var result: PhoneMicResult = PhoneMicResult.Success(
            ByteArray(6400) { index -> if ((index / 2) % 2 == 0) 0x11 else 0xE1.toByte() }
        ),
    ) : PhoneMicCapture {
        var calls = 0
        var lastStop: HardStopController? = null
        override fun capture(stop: HardStopController): PhoneMicResult {
            calls++
            lastStop = stop
            return result
        }
    }

    private class FakePhonePermission(var granted: Boolean = true) : PhoneMicPermission {
        var requested = 0
        var canRequest = true
        override fun isGranted(): Boolean = granted
        override fun request(): Boolean {
            requested++
            return canRequest
        }
    }

    @Test
    fun `voice source routing follows peripheral mic in auto and forces phone mic on micless boards`() {
        val phoneMic = FakePhoneMic()
        val permission = FakePhonePermission()
        val statuses = CopyOnWriteArrayList<String>()
        val goals = mutableListOf<String>()
        var listenCalls = 0
        val voiceControl = object : PeripheralVoiceControl {
            override fun setMuted(muted: Boolean): Boolean = true
            override fun openFollowUpListen(): Boolean {
                listenCalls++
                return true
            }
        }
        var micState = HidMicState.READY
        var connected = true
        var mode = VoiceSourceMode.AUTO
        val speech = SpeechCoordinator(
            engine = FakeTts(),
            mute = voiceControl,
            feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
        )
        val coordinator = VoiceDialogCoordinator(
            speech = speech,
            voiceControl = voiceControl,
            transcribePcm = { _, _ -> AsrResult.Success("打开设置") },
            runGoal = { goal ->
                goals += goal
                RunResult(LocalAgentRuntime.STATUS_FINISHED, 1)
            },
            onHardStop = {},
            onStatus = { statuses += it },
            asrExecutor = { it.run() },
            taskExecutor = { it.run() },
            phoneCaptureExecutor = { it.run() },
            phoneMic = phoneMic,
            phoneMicPermission = permission,
            sourceMode = { mode },
            peripheralMicState = { micState },
            peripheralConnected = { connected },
        )

        // 带麦 + 自动：完全走板载免唤醒，零手机麦调用
        assertTrue(coordinator.openManualVoiceListen())
        assertEquals(1, listenCalls)
        assertEquals(0, phoneMic.calls)

        // 自动 + 无麦：改走手机麦短时采集
        listenCalls = 0
        micState = HidMicState.ABSENT
        assertTrue(coordinator.openManualVoiceListen())
        assertEquals(0, listenCalls)
        assertEquals(1, phoneMic.calls)
        assertEquals(listOf("打开设置"), goals)

        // 强制外设麦：即使无麦也绝不静默改用手机麦
        mode = VoiceSourceMode.PERIPHERAL
        goals.clear()
        phoneMic.calls = 0
        assertTrue(coordinator.openManualVoiceListen())
        assertEquals(1, listenCalls)
        assertEquals(0, phoneMic.calls)

        // 强制手机麦：按需采集
        mode = VoiceSourceMode.PHONE
        phoneMic.calls = 0
        assertTrue(coordinator.openManualVoiceListen())
        assertEquals(1, phoneMic.calls)
        assertTrue(statuses.any { it.contains("手机麦克风") })
    }

    @Test
    fun `phone mic permission is requested lazily and denied permission never blocks manual failure feedback`() {
        val phoneMic = FakePhoneMic()
        val permission = FakePhonePermission(granted = false)
        val statuses = CopyOnWriteArrayList<String>()
        var listenCalls = 0
        val voiceControl = object : PeripheralVoiceControl {
            override fun setMuted(muted: Boolean): Boolean = true
            override fun openFollowUpListen(): Boolean {
                listenCalls++
                return true
            }
        }
        val coordinator = VoiceDialogCoordinator(
            speech = SpeechCoordinator(
                engine = FakeTts(),
                mute = voiceControl,
                feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
            ),
            voiceControl = voiceControl,
            transcribePcm = { _, _ -> AsrResult.Success("不应转写") },
            runGoal = { RunResult(LocalAgentRuntime.STATUS_FINISHED, 1) },
            onHardStop = {},
            onStatus = { statuses += it },
            asrExecutor = { it.run() },
            taskExecutor = { it.run() },
            phoneCaptureExecutor = { it.run() },
            phoneMic = phoneMic,
            phoneMicPermission = permission,
            sourceMode = { VoiceSourceMode.PHONE },
            peripheralMicState = { HidMicState.ABSENT },
            peripheralConnected = { true },
        )
        assertTrue(coordinator.openManualVoiceListen())
        assertEquals(1, permission.requested)
        assertEquals(0, phoneMic.calls)
        assertEquals(0, listenCalls)
        assertTrue(statuses.any { it.contains("请允许录音权限") })
    }

    @Test
    fun `board button mic request starts phone capture and board stop event hard stops immediately`() {
        val phoneMic = FakePhoneMic()
        val permission = FakePhonePermission(granted = true)
        val statuses = CopyOnWriteArrayList<String>()
        var hardStops = 0
        val tts = FakeTts()
        val speech = SpeechCoordinator(
            engine = tts,
            mute = FakeVoiceControl(),
            feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
        )
        val coordinator = VoiceDialogCoordinator(
            speech = speech,
            voiceControl = FakeVoiceControl(),
            transcribePcm = { _, _ -> AsrResult.Success("返回桌面") },
            runGoal = { RunResult(LocalAgentRuntime.STATUS_FINISHED, 1) },
            onHardStop = { hardStops++ },
            onStatus = { statuses += it },
            asrExecutor = { it.run() },
            taskExecutor = { it.run() },
            phoneCaptureExecutor = { it.run() },
            phoneMic = phoneMic,
            phoneMicPermission = permission,
            sourceMode = { VoiceSourceMode.AUTO },
            peripheralMicState = { HidMicState.ABSENT },
            peripheralConnected = { true },
        )
        coordinator.onPeripheralEvent(PeripheralControlEvent.BUTTON_MIC_REQUEST)
        assertEquals(1, phoneMic.calls)
        assertTrue(statuses.any { it.contains("外设按键已请求手机麦克风") })

        // 播报进行中按 BOOT 急停：必须同时中止当前 TTS 播报（stop 被调用），不能只停任务。
        assertTrue(speech.speak("正在播报的问题，请稍候") {})
        assertEquals(0, tts.stoppedCount)
        coordinator.onPeripheralEvent(PeripheralControlEvent.BUTTON_STOP)
        assertEquals(1, hardStops)
        assertEquals("BOOT 急停必须恰好中止一次正在进行的播报", 1, tts.stoppedCount)
        assertEquals(VoiceDialogState.IDLE, coordinator.state)
        assertTrue(statuses.any { it.contains("已按外设按键停止") })
    }

    @Test
    fun `cancelAll interrupts an in-flight phone mic capture and the capture executor always releases`() {
        val started = CountDownLatch(1)
        val released = CountDownLatch(1)
        val stop = object : PhoneMicCapture {
            override fun capture(stop: HardStopController): PhoneMicResult {
                started.countDown()
                stop.register { released.countDown() }
                released.await(2, TimeUnit.SECONDS)
                return if (stop.isStopped()) PhoneMicResult.Failure("已急停")
                else PhoneMicResult.Success(ByteArray(6400))
            }
        }
        val coordinator = VoiceDialogCoordinator(
            speech = SpeechCoordinator(
                engine = FakeTts(),
                mute = FakeVoiceControl(),
                feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
            ),
            voiceControl = FakeVoiceControl(),
            transcribePcm = { _, _ -> AsrResult.Success("不应转写") },
            runGoal = { RunResult(LocalAgentRuntime.STATUS_FINISHED, 1) },
            onHardStop = {},
            phoneMic = stop,
            phoneMicPermission = FakePhonePermission(),
            sourceMode = { VoiceSourceMode.PHONE },
            peripheralMicState = { HidMicState.ABSENT },
            peripheralConnected = { true },
            phoneCaptureExecutor = Executors.newSingleThreadExecutor(),
        )
        assertTrue(coordinator.openManualVoiceListen())
        assertTrue(started.await(2, TimeUnit.SECONDS))
        coordinator.cancelAll()
        assertTrue("急停必须立即释放录音通道", released.await(2, TimeUnit.SECONDS))
    }


    @Test
    fun `ask_user on micless board opens a short phone mic follow-up after the tail guard`() {
        val tts = FakeTts()
        val phoneMic = FakePhoneMic()
        val tailScheduler = ManualScheduler()
        val followUpScheduler = ManualScheduler()
        var listenCalls = 0
        val voiceControl = object : PeripheralVoiceControl {
            override fun setMuted(muted: Boolean): Boolean = true
            override fun openFollowUpListen(): Boolean {
                listenCalls++
                return true
            }
        }
        val goals = mutableListOf<String>()
        val coordinator = VoiceDialogCoordinator(
            speech = SpeechCoordinator(
                engine = tts,
                mute = voiceControl,
                feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
                tailGuardMs = SpeechCoordinator.DEFAULT_TAIL_GUARD_MS,
                scheduleAfter = tailScheduler::schedule,
            ),
            voiceControl = voiceControl,
            transcribePcm = { _, _ -> AsrResult.Success("南区店") },
            runGoal = { goal ->
                goals += goal
                RunResult(LocalAgentRuntime.STATUS_FINISHED, 1)
            },
            onHardStop = {},
            scheduleFollowUpTimeout = followUpScheduler::schedule,
            asrExecutor = { it.run() },
            taskExecutor = { it.run() },
            phoneCaptureExecutor = { it.run() },
            phoneMic = phoneMic,
            phoneMicPermission = FakePhonePermission(),
            sourceMode = { VoiceSourceMode.AUTO },
            peripheralMicState = { HidMicState.ABSENT },
            peripheralConnected = { true },
        )

        coordinator.onGoalFinished("点麦当劳套餐", RunResult(LocalAgentRuntime.STATUS_ASK_USER, 1, reply = "选哪家分店？"))
        assertEquals(0, phoneMic.calls)
        tts.finishLast()
        assertEquals(0, phoneMic.calls)
        tailScheduler.runAll()
        assertEquals("尾音窗后无麦形态应改开手机麦续听", 1, phoneMic.calls)
        assertEquals("无麦形态不得下发外设 'l'", 0, listenCalls)
        assertEquals(1, goals.size)
        assertTrue(goals.single().contains("点麦当劳套餐"))
        assertTrue(goals.single().contains("选哪家分店？"))
        assertTrue(goals.single().contains("南区店"))
    }

    @Test
    fun `duplicate phone mic triggers keep the first stop controller actionable`() {
        val started = CountDownLatch(1)
        val released = CountDownLatch(1)
        var calls = 0
        val capture = object : PhoneMicCapture {
            override fun capture(stop: HardStopController): PhoneMicResult {
                calls++
                stop.register { released.countDown() }
                started.countDown()
                released.await(2, TimeUnit.SECONDS)
                return PhoneMicResult.Failure("已急停")
            }
        }
        val statuses = CopyOnWriteArrayList<String>()
        val executor = Executors.newSingleThreadExecutor()
        val coordinator = VoiceDialogCoordinator(
            speech = SpeechCoordinator(
                engine = FakeTts(),
                mute = FakeVoiceControl(),
                feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
            ),
            voiceControl = FakeVoiceControl(),
            transcribePcm = { _, _ -> AsrResult.Success("不应转写") },
            runGoal = { RunResult(LocalAgentRuntime.STATUS_FINISHED, 1) },
            onHardStop = {},
            onStatus = { statuses += it },
            phoneMic = capture,
            phoneMicPermission = FakePhonePermission(),
            sourceMode = { VoiceSourceMode.PHONE },
            peripheralMicState = { HidMicState.ABSENT },
            peripheralConnected = { true },
            phoneCaptureExecutor = executor,
        )
        assertTrue(coordinator.openManualVoiceListen())
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertFalse("重复触发必须被拒绝", coordinator.openManualVoiceListen())
        assertEquals(1, calls)
        coordinator.cancelAll()
        assertTrue("急停仍须命中第一次采集的控制器", released.await(2, TimeUnit.SECONDS))
        executor.shutdownNow()
    }

    @Test
    fun `restarting phone mic right after hard stop keeps the new session listening`() {
        val firstStarted = CountDownLatch(1)
        val firstRelease = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val secondRelease = CountDownLatch(1)
        var calls = 0
        val capture = object : PhoneMicCapture {
            override fun capture(stop: HardStopController): PhoneMicResult {
                when (++calls) {
                    1 -> {
                        firstStarted.countDown()
                        firstRelease.await(2, TimeUnit.SECONDS)
                    }
                    else -> {
                        secondStarted.countDown()
                        secondRelease.await(2, TimeUnit.SECONDS)
                    }
                }
                return PhoneMicResult.Failure("已急停")
            }
        }
        val listeningEvents = CopyOnWriteArrayList<Boolean>()
        val executor = Executors.newSingleThreadExecutor()
        val coordinator = VoiceDialogCoordinator(
            speech = SpeechCoordinator(
                engine = FakeTts(),
                mute = FakeVoiceControl(),
                feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
            ),
            voiceControl = FakeVoiceControl(),
            transcribePcm = { _, _ -> AsrResult.Success("不应转写") },
            runGoal = { RunResult(LocalAgentRuntime.STATUS_FINISHED, 1) },
            onHardStop = {},
            onFollowUpListeningChanged = { listeningEvents += it },
            phoneMic = capture,
            phoneMicPermission = FakePhonePermission(),
            sourceMode = { VoiceSourceMode.PHONE },
            peripheralMicState = { HidMicState.ABSENT },
            peripheralConnected = { true },
            phoneCaptureExecutor = executor,
        )
        try {
            assertTrue(coordinator.openManualVoiceListen())
            assertTrue(firstStarted.await(2, TimeUnit.SECONDS))

            coordinator.cancelAll()
            assertTrue("急停后必须能立即重开手机麦", coordinator.openManualVoiceListen())
            firstRelease.countDown()
            assertTrue("新会话应进入采集", secondStarted.await(2, TimeUnit.SECONDS))
            assertTrue("旧会话结束后不得把新会话的收音中状态复位", listeningEvents.last())
            secondRelease.countDown()
        } finally {
            firstRelease.countDown()
            secondRelease.countDown()
            coordinator.cancelAll()
            executor.shutdownNow()
        }
    }

    @Test
    fun `phone mic permission result resumes the pending trigger and denied request keeps guidance`() {
        val phoneMic = FakePhoneMic()
        val permission = FakePhonePermission(granted = false)
        val statuses = CopyOnWriteArrayList<String>()
        val coordinator = VoiceDialogCoordinator(
            speech = SpeechCoordinator(
                engine = FakeTts(),
                mute = FakeVoiceControl(),
                feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
            ),
            voiceControl = FakeVoiceControl(),
            transcribePcm = { _, _ -> AsrResult.Success("不应转写") },
            runGoal = { RunResult(LocalAgentRuntime.STATUS_FINISHED, 1) },
            onHardStop = {},
            onStatus = { statuses += it },
            asrExecutor = { it.run() },
            taskExecutor = { it.run() },
            phoneCaptureExecutor = { it.run() },
            phoneMic = phoneMic,
            phoneMicPermission = permission,
            sourceMode = { VoiceSourceMode.PHONE },
            peripheralMicState = { HidMicState.ABSENT },
            peripheralConnected = { true },
        )

        assertTrue(coordinator.openManualVoiceListen())
        assertEquals(1, permission.requested)
        assertEquals(0, phoneMic.calls)
        permission.granted = true
        coordinator.onPhonePermissionResult(true)
        assertEquals("授权后应自动补开被拦下的收音", 1, phoneMic.calls)

        permission.canRequest = false
        permission.granted = false
        val callsBefore = phoneMic.calls
        assertFalse(coordinator.openManualVoiceListen())
        assertEquals(callsBefore, phoneMic.calls)
        assertTrue(statuses.any { it.contains("未授予麦克风录音权限") && it.contains("打字与外设点按不受影响") })

        coordinator.onPhonePermissionResult(false)
        assertTrue(statuses.any { it.contains("未授予麦克风录音权限") })
        assertEquals(callsBefore, phoneMic.calls)
    }

    @Test
    fun `speaking question ignores microphone button request and keeps follow-up context`() {
        val tts = FakeTts()
        val phoneMic = FakePhoneMic()
        val tailScheduler = ManualScheduler()
        val followUpScheduler = ManualScheduler()
        val statuses = CopyOnWriteArrayList<String>()
        val goals = mutableListOf<String>()
        val coordinator = VoiceDialogCoordinator(
            speech = SpeechCoordinator(
                engine = tts,
                mute = FakeVoiceControl(),
                feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
                tailGuardMs = SpeechCoordinator.DEFAULT_TAIL_GUARD_MS,
                scheduleAfter = tailScheduler::schedule,
            ),
            voiceControl = FakeVoiceControl(),
            transcribePcm = { _, _ -> AsrResult.Success("南区店") },
            runGoal = { goal ->
                goals += goal
                RunResult(LocalAgentRuntime.STATUS_FINISHED, 1)
            },
            onHardStop = {},
            onStatus = { statuses += it },
            scheduleFollowUpTimeout = followUpScheduler::schedule,
            asrExecutor = { it.run() },
            taskExecutor = { it.run() },
            phoneCaptureExecutor = { it.run() },
            phoneMic = phoneMic,
            phoneMicPermission = FakePhonePermission(),
            sourceMode = { VoiceSourceMode.AUTO },
            peripheralMicState = { HidMicState.ABSENT },
            peripheralConnected = { true },
        )

        coordinator.onGoalFinished("点麦当劳套餐", RunResult(LocalAgentRuntime.STATUS_ASK_USER, 1, reply = "选哪家分店？"))
        assertEquals(VoiceDialogState.SPEAKING_QUESTION, coordinator.state)
        coordinator.onPeripheralEvent(PeripheralControlEvent.BUTTON_MIC_REQUEST)
        assertEquals("播报提问时不得开麦自录 TTS", 0, phoneMic.calls)
        assertEquals(VoiceDialogState.SPEAKING_QUESTION, coordinator.state)
        assertTrue(statuses.any { it.contains("正在播报问题") })

        tts.finishLast()
        tailScheduler.runAll()
        assertEquals("追问上下文不得因按键被清空", 1, phoneMic.calls)
        assertEquals(1, goals.size)
        assertTrue(goals.single().contains("点麦当劳套餐"))
        assertTrue(goals.single().contains("选哪家分店？"))
    }

    @Test
    fun `minimal mode silently rejects boot mic request and every voice capture entry while keeping hardware stop`() {
        val tts = FakeTts()
        val phoneMic = FakePhoneMic()
        val permission = FakePhonePermission()
        val statuses = CopyOnWriteArrayList<String>()
        val transcriptions = CopyOnWriteArrayList<String>()
        var listenCalls = 0
        var hardStops = 0
        var minimal = true
        var micState = HidMicState.ABSENT
        val voiceControl = object : PeripheralVoiceControl {
            override fun setMuted(muted: Boolean): Boolean = true
            override fun openFollowUpListen(): Boolean {
                listenCalls++
                return true
            }
        }
        val speech = SpeechCoordinator(
            engine = tts,
            mute = voiceControl,
            feedback = object : VoiceFeedback { override fun notify(message: String) = Unit },
        )
        val coordinator = VoiceDialogCoordinator(
            speech = speech,
            voiceControl = voiceControl,
            transcribePcm = { _, _ -> AsrResult.Success("不应转写") },
            runGoal = { RunResult(LocalAgentRuntime.STATUS_FINISHED, 1) },
            onHardStop = { hardStops++ },
            onStatus = { statuses += it },
            asrExecutor = { it.run() },
            taskExecutor = { it.run() },
            phoneCaptureExecutor = { it.run() },
            phoneMic = phoneMic,
            phoneMicPermission = permission,
            sourceMode = { VoiceSourceMode.AUTO },
            peripheralMicState = { micState },
            peripheralConnected = { true },
            onTranscript = { text, _ -> transcriptions += text },
            minimalModeProvider = { minimal },
        )

        // 极简模式：手动/追问/按键/BLE 音频/权限回调全部静默拒绝，零手机麦与零板载开麦。
        assertFalse(coordinator.openManualVoiceListen())
        assertFalse(coordinator.reopenFollowUpListen("目标", "问题"))
        coordinator.onPeripheralEvent(PeripheralControlEvent.BUTTON_MIC_REQUEST)
        coordinator.onPhonePermissionResult(true)
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_START, 0))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_DATA, 1, ByteArray(10) { 0x11 }))
        coordinator.onBleAudioPacket(buildPacket(BleVoiceGatt.FLAG_END, 2))
        assertEquals(0, phoneMic.calls)
        assertEquals(0, permission.requested)
        assertEquals(0, listenCalls)
        assertEquals(VoiceDialogState.IDLE, coordinator.state)
        assertTrue("极简模式开麦请求应静默拒绝，不输出状态文案：$statuses", statuses.isEmpty())
        assertTrue("极简模式不得产生转录：$transcriptions", transcriptions.isEmpty())

        // BOOT 硬件急停继续有效：中止播报并触发硬急停。
        assertTrue(speech.speak("播报中") {})
        coordinator.onPeripheralEvent(PeripheralControlEvent.BUTTON_STOP)
        assertEquals(1, hardStops)
        assertEquals(1, tts.stoppedCount)
        assertEquals(VoiceDialogState.IDLE, coordinator.state)

        // 切回全功能模式后同一协调器恢复板载收音入口。
        minimal = false
        micState = HidMicState.READY
        assertTrue(coordinator.openManualVoiceListen())
        assertEquals(1, listenCalls)
        assertEquals(0, phoneMic.calls)
    }
}
