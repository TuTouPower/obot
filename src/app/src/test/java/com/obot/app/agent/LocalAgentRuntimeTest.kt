package com.obot.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAgentRuntimeTest {
    private class FakeFrames(initial: AgentFrame) : FrameSource {
        val frames = mutableListOf(initial)
        var nextDigest: String? = null
        var provideNewer = true
        override fun latest(): AgentFrame? = frames.lastOrNull()
        override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame? {
            if (!provideNewer) return null
            val digest = nextDigest ?: "d${frames.size + 1}"
            val frame = AgentFrame(seq + 1, "b64", digest, seq + 1)
            frames.add(frame)
            return frame
        }
    }

    private class FakeObserver(var snapshot: UiSnapshot) : UiObserver {
        override fun snapshot(): UiSnapshot = snapshot
        override fun elements(): List<String> = listOf("btn")
    }

    private class FakeDecider(
        private val decision: Decision,
        private val script: MutableList<Decision> = mutableListOf(),
        private val autoFrameSeq: Boolean = false,
    ) : Decider {
        val seenFrames = mutableListOf<Long>()
        var calls = 0
        override fun decide(
            goal: String,
            frame: AgentFrame,
            observation: ObservationView,
            memory: List<String>,
            step: Int,
        ): Decision {
            calls++
            seenFrames += frame.seq
            val next = if (script.isNotEmpty()) script.removeAt(0) else decision
            return if (autoFrameSeq && next.frameSeq == null) next.copy(frameSeq = frame.seq) else next
        }
    }

    private class FakeActuator : Actuator {
        val actions = mutableListOf<AgentAction>()
        var ok = true
        var releases = 0
        override fun execute(action: AgentAction): ExecutionResult {
            actions += action
            return ExecutionResult(ok, if (ok) "" else "执行失败")
        }
        override fun releaseAll() { releases++ }
    }

    private class FakeFeedback : AgentFeedback {
        val messages = mutableListOf<String>()
        override fun notify(message: String) { messages += message }
    }

    private fun fixture(
        decision: Decision,
        maxSteps: Int = 3,
        stuckThreshold: Int = 2,
        script: MutableList<Decision> = mutableListOf(),
        autoFrameSeq: Boolean = false,
        stop: HardStopController = HardStopController(),
    ): Fixture {
        val frames = FakeFrames(AgentFrame(1, "b64", "d1", 1))
        val observer = FakeObserver(UiSnapshot(AgentPackages.TEST_APP))
        val actuator = FakeActuator()
        val feedback = FakeFeedback()
        val decider = FakeDecider(decision, script, autoFrameSeq)
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps, stuckThreshold, frameTimeoutMs = 10),
            frames = frames,
            observer = observer,
            decider = decider,
            actuator = actuator,
            feedback = feedback,
            stop = stop,
        )
        return Fixture(runtime, frames, observer, actuator, feedback, stop, decider)
    }

    private data class Fixture(
        val runtime: LocalAgentRuntime,
        val frames: FakeFrames,
        val observer: FakeObserver,
        val actuator: FakeActuator,
        val feedback: FakeFeedback,
        val stop: HardStopController,
        val decider: FakeDecider,
    )

    private fun tapDecision(frameSeq: Long? = null) = Decision(
        action = AgentAction.Tap(100, 200),
        thought = "点击",
        frameSeq = frameSeq,
    )

    @Test
    fun `tier zero intent skips frames and model`() {
        val f = fixture(tapDecision())
        val result = f.runtime.run("打开测试App")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, result.status)
        assertEquals(listOf<AgentAction>(AgentAction.Launch(AgentPackages.TEST_APP)), f.actuator.actions)
        assertEquals(0, f.decider.calls)
    }

    @Test
    fun `finish exits with reply after executing the action`() {
        val f = fixture(
            tapDecision(frameSeq = 1L),
            script = mutableListOf(tapDecision(frameSeq = 1L), Decision(action = AgentAction.Finish, reply = "完成", frameSeq = 2L)),
        )
        val result = f.runtime.run("填写表单")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, result.status)
        assertEquals("完成", result.reply)
        assertEquals(listOf<AgentAction>(AgentAction.Tap(100, 200)), f.actuator.actions)
        assertTrue(f.feedback.messages.isNotEmpty())
    }

    @Test
    fun `missing decision frame sequence is rejected before dispatch`() {
        val f = fixture(tapDecision())
        val result = f.runtime.run("点击按钮")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_STALE, result.status)
        assertTrue(f.actuator.actions.isEmpty())
    }

    @Test
    fun `stale decision frame is rejected before any hid report`() {
        val f = fixture(tapDecision(frameSeq = 999L))
        val result = f.runtime.run("填写表单")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_STALE, result.status)
        assertTrue(f.actuator.actions.isEmpty())
    }

    @Test
    fun `missing fresh frame after execution blocks the loop`() {
        val f = fixture(tapDecision(frameSeq = 1L))
        f.frames.provideNewer = false
        val result = f.runtime.run("填写表单")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_STALE, result.status)
        assertEquals(1, f.actuator.actions.size)
    }

    @Test
    fun `risk snapshot blocks before model call and speaks a prompt`() {
        val f = fixture(tapDecision())
        f.observer.snapshot = UiSnapshot(AgentPackages.TEST_APP, locked = true)
        val result = f.runtime.run("填写表单")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, result.status)
        assertTrue(f.actuator.actions.isEmpty())
        assertTrue(f.feedback.messages.any { it.contains("请本人操作") })
    }

    @Test
    fun `model risk with contextual reply speaks natural confirm handoff`() {
        val reply = "已选好热奶茶并来到支付页，请本人核对金额后完成付款"
        val f = fixture(Decision(risk = true, reply = reply, thought = "支付界面", frameSeq = 1L))
        val result = f.runtime.run("填写表单")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, result.status)
        assertEquals(RiskHandoffKind.CONFIRM, result.handoffKind)
        assertEquals(reply, result.reply)
        assertTrue(f.actuator.actions.isEmpty())
        assertTrue("应直接播报模型上下文交接文案: ${f.feedback.messages}", f.feedback.messages.contains(reply))
    }

    @Test
    fun `model risk context reply is trimmed for concise speech and capsule`() {
        val longReply = "已选好热奶茶并来到支付页，请本人核对金额后完成付款。".repeat(8)
        val f = fixture(Decision(risk = true, reply = longReply, thought = "支付页面", frameSeq = 1L))
        val result = f.runtime.run("填写表单")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, result.status)
        assertEquals(RiskHandoffKind.CONFIRM, result.handoffKind)
        assertTrue("接管文案必须裁剪", result.reply.length <= 80)
        assertTrue("裁剪后须保留语义结尾标识", result.reply.endsWith("…"))
        assertEquals(result.reply, f.feedback.messages.last())
    }

    @Test
    fun `model risk without reply falls back to specific natural safety handoff`() {
        val f = fixture(Decision(risk = true, thought = "密码输入页面", frameSeq = 1L))
        val result = f.runtime.run("填写表单")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, result.status)
        assertEquals(RiskHandoffKind.SAFETY, result.handoffKind)
        assertTrue(result.reply.contains("密码"))
        assertTrue(result.reply.contains("本人"))
        assertFalse(result.blockedReason.contains("模型标记高风险"))
        assertTrue(f.actuator.actions.isEmpty())
        assertTrue(f.feedback.messages.any { it.contains("密码") && it.contains("本人") })
    }

    @Test
    fun `handoff message clamp keeps exactly 80 chars and ellipsizes at 81`() {
        val exact80 = "款".repeat(80)
        assertEquals(80, exact80.length)
        assertEquals(exact80, RiskGuard.clampMessage(exact80))
        assertFalse(RiskGuard.clampMessage(exact80).endsWith("…"))

        val over81 = "款".repeat(81)
        assertEquals(81, over81.length)
        val clamped = RiskGuard.clampMessage(over81)
        assertEquals(80, clamped.length)
        assertTrue(clamped.endsWith("…"))
        assertEquals("款".repeat(79) + "…", clamped)

        // 常量改大（>80）时 81 字输入不再被裁剪到 80，上方长度字面断言必须变红。
        assertEquals("短文案", RiskGuard.clampMessage("  短文案  "))
    }

    @Test
    fun `model risk with blank reply falls back to thought scene handoff`() {
        val f = fixture(Decision(risk = true, reply = "   ", thought = "支付页面", frameSeq = 1L))
        val result = f.runtime.run("填写表单")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, result.status)
        assertEquals(RiskHandoffKind.CONFIRM, result.handoffKind)
        assertTrue("空白 reply 不得透传为空文案: '${result.reply}'", result.reply.isNotBlank())
        assertTrue(result.reply.contains("支付确认环节"))
        assertTrue(f.actuator.actions.isEmpty())
    }

    @Test
    fun `model risk without reply prefers snapshot hard gate over thought scene`() {
        val notice = RiskGuard.noticeForModelRisk(
            reply = null,
            riskKind = null,
            thought = "支付页面",
            snapshot = UiSnapshot(AgentPackages.TEST_APP, passwordField = true, allowedPackage = true),
        )
        assertEquals(RiskHandoffKind.SAFETY, notice.kind)
        assertTrue("无 reply 时当屏密码门禁优先于 thought 支付场景: ${notice.message}", notice.message.contains("密码"))
        assertTrue(notice.message.contains("本人操作"))

        val thoughtOnly = RiskGuard.noticeForModelRisk(
            reply = null,
            riskKind = null,
            thought = "支付页面",
            snapshot = UiSnapshot(AgentPackages.TEST_APP, allowedPackage = true),
        )
        assertEquals(RiskHandoffKind.CONFIRM, thoughtOnly.kind)
        assertTrue(thoughtOnly.message.contains("支付确认环节"))
    }

    @Test
    fun `model risk reply with safety wording and bare confirm infers safety without explicit kind`() {
        val f = fixture(
            Decision(risk = true, reply = "受系统保护，请确认后继续", thought = "界面受保护", frameSeq = 1L),
        )
        val result = f.runtime.run("填写表单")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, result.status)
        assertEquals(RiskHandoffKind.SAFETY, result.handoffKind)
        assertEquals("受系统保护，请确认后继续", result.reply)
        assertTrue(f.actuator.actions.isEmpty())
    }

    @Test
    fun `fast path is blocked on a locked device`() {
        val f = fixture(tapDecision())
        f.observer.snapshot = UiSnapshot(AgentPackages.TEST_APP, locked = true)
        val result = f.runtime.run("打开测试App")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, result.status)
        assertTrue(f.actuator.actions.isEmpty())
        assertTrue(f.feedback.messages.any { it.contains("请本人操作") })
    }

    @Test
    fun `ask_user converges without an action`() {
        val f = fixture(Decision(askUser = "请本人确认", frameSeq = 1L))
        val result = f.runtime.run("填写表单")
        assertEquals(LocalAgentRuntime.STATUS_ASK_USER, result.status)
        assertEquals("请本人确认", result.reply)
        assertTrue(f.actuator.actions.isEmpty())
    }

    @Test
    fun `unchanged frames stop after the configured threshold`() {
        val f = fixture(tapDecision(), stuckThreshold = 2, autoFrameSeq = true)
        f.frames.nextDigest = "same"
        val result = f.runtime.run("填写表单")
        assertEquals(LocalAgentRuntime.STATUS_STOPPED_STUCK, result.status)
        assertEquals(3, f.actuator.actions.size)
    }

    @Test
    fun `step limit is enforced`() {
        val f = fixture(tapDecision(), maxSteps = 3, stuckThreshold = 5, autoFrameSeq = true)
        val result = f.runtime.run("填写表单")
        assertEquals(LocalAgentRuntime.STATUS_MAX_STEPS, result.status)
        assertEquals(3, result.stepsExecuted)
    }

    @Test
    fun `model errors stop as stuck after threshold`() {
        val f = fixture(Decision(error = "invalid_action_json"), stuckThreshold = 2)
        val result = f.runtime.run("填写表单")
        assertEquals(LocalAgentRuntime.STATUS_STOPPED_STUCK, result.status)
        assertTrue(f.actuator.actions.isEmpty())
    }

    @Test
    fun `global AgentStopHub hard stop cancels runtime and releases hid keys within one second`() {
        var released = 0
        AgentStopHub.installHid(object : HidControl {
            override fun releaseAll() { released++ }
        })
        AgentStopHub.controller().reset()
        try {
            val f = fixture(tapDecision(frameSeq = 1L), stop = AgentStopHub.controller())
            val elapsed = AgentStopHub.hardStop()
            val result = f.runtime.run("点击按钮")
            assertTrue(elapsed < 1_000L)
            assertEquals(1, released)
            assertTrue(AgentStopHub.controller().isStopped())
            assertEquals(LocalAgentRuntime.STATUS_STOPPED, result.status)
            assertTrue(f.actuator.actions.isEmpty())
        } finally {
            AgentStopHub.installHid(NoOpHidControl)
            AgentStopHub.controller().reset()
        }
    }

    @Test
    fun `foreground transition during model inference discards stale action and retries on fresh window`() {
        var nextSeq = 0L
        val frames = object : FrameSource {
            override fun latest(): AgentFrame {
                nextSeq++
                return AgentFrame(nextSeq, "b64-$nextSeq", "digest-$nextSeq", nextSeq * 100L)
            }
            override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame? = latest()
        }
        var foregroundPkg = AgentPackages.SELF_APP
        val observer = object : UiObserver {
            override fun snapshot(): UiSnapshot = UiSnapshot(foregroundPkg, allowedPackage = true)
            override fun elements(): List<String> = listOf("选择应用", "微信", "微信分身")
        }
        val observedPackages = mutableListOf<String>()
        val lastSummaries = mutableListOf<String?>()
        val decider = object : Decider {
            override fun decide(
                goal: String,
                frame: AgentFrame,
                observation: ObservationView,
                memory: List<String>,
                step: Int,
            ): Decision {
                observedPackages += observation.foregroundPackage
                lastSummaries += observation.lastActionSummary
                return if (frame.seq == 1L) {
                    foregroundPkg = "com.android.intentresolver"
                    Decision(
                        action = AgentAction.Tap(100, 200),
                        thought = "旧画面动作",
                        frameSeq = frame.seq,
                        notes = listOf("过期备注不应落账"),
                    )
                } else {
                    Decision(
                        action = AgentAction.Finish,
                        reply = "已识别分身弹窗",
                        frameSeq = frame.seq,
                    )
                }
            }
        }
        val actuator = FakeActuator()
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 1, stuckThreshold = 3, frameTimeoutMs = 10),
            frames = frames,
            observer = observer,
            decider = decider,
            actuator = actuator,
            feedback = FakeFeedback(),
            stop = HardStopController(),
        )

        val result = runtime.run("打开微信")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, result.status)
        assertEquals("已识别分身弹窗", result.reply)
        assertTrue("切台时不得执行旧画面的点击动作", actuator.actions.isEmpty())
        assertTrue("切台丢弃的旧决策备注不得保留", result.notes.isEmpty())
        assertEquals(listOf(AgentPackages.SELF_APP, "com.android.intentresolver"), observedPackages)
        assertTrue(lastSummaries[1]?.contains("com.android.intentresolver") == true)
    }

    @Test
    fun `repeated foreground oscillation stops at stuckThreshold with blocked_stale`() {
        var nextSeq = 0L
        val frames = object : FrameSource {
            override fun latest(): AgentFrame {
                nextSeq++
                return AgentFrame(nextSeq, "b64-$nextSeq", "digest-$nextSeq", nextSeq * 100L)
            }
            override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame? = latest()
        }
        var foregroundPkg = AgentPackages.SELF_APP
        val observer = object : UiObserver {
            override fun snapshot(): UiSnapshot = UiSnapshot(foregroundPkg, allowedPackage = true)
            override fun elements(): List<String> = emptyList()
        }
        var deciderCalls = 0
        val decider = object : Decider {
            override fun decide(
                goal: String,
                frame: AgentFrame,
                observation: ObservationView,
                memory: List<String>,
                step: Int,
            ): Decision {
                deciderCalls++
                foregroundPkg = if (foregroundPkg == AgentPackages.SELF_APP) {
                    "com.android.intentresolver"
                } else {
                    AgentPackages.SELF_APP
                }
                return Decision(action = AgentAction.Tap(100, 200), frameSeq = frame.seq)
            }
        }
        val actuator = FakeActuator()
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 5, stuckThreshold = 2, frameTimeoutMs = 10),
            frames = frames,
            observer = observer,
            decider = decider,
            actuator = actuator,
            feedback = FakeFeedback(),
            stop = HardStopController(),
        )

        val result = runtime.run("打开微信")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_STALE, result.status)
        assertEquals("前台或锁屏状态已变化", result.blockedReason)
        assertEquals(2, deciderCalls)
        assertTrue(actuator.actions.isEmpty())
    }

    @Test
    fun `installed app resolver maps aliases, chinese labels, and package tokens to real package names`() {
        val installed = listOf(
            "com.sankuai.meituan" to "美团",
            "com.tencent.mm" to "微信",
            "com.xingin.xhs" to "小红书",
        )
        assertEquals("com.sankuai.meituan", InstalledAppResolver.resolveCandidatePackage("com.meituan.android", installed))
        assertEquals("com.sankuai.meituan", InstalledAppResolver.resolveCandidatePackage("美团", installed))
        assertEquals("com.xingin.xhs", InstalledAppResolver.resolveCandidatePackage("小红书", installed))
        assertEquals(null, InstalledAppResolver.resolveCandidatePackage("com.unknown.app", installed))
    }

    @Test
    fun `failed launch recovers on next step while non-launch execution failure terminates immediately`() {
        var nextSeq = 0L
        val frames = object : FrameSource {
            override fun latest(): AgentFrame {
                nextSeq++
                return AgentFrame(nextSeq, "b64-$nextSeq", "digest-$nextSeq", nextSeq * 100L)
            }
            override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame? = latest()
        }
        val observer = FakeObserver(UiSnapshot(AgentPackages.SELF_APP, allowedPackage = true))
        val observedSummaries = mutableListOf<String?>()
        val decider = object : Decider {
            override fun decide(
                goal: String,
                frame: AgentFrame,
                observation: ObservationView,
                memory: List<String>,
                step: Int,
            ): Decision {
                observedSummaries += observation.lastActionSummary
                return when (step) {
                    1 -> Decision(action = AgentAction.Launch("com.meituan.android"), frameSeq = frame.seq)
                    2 -> Decision(action = AgentAction.Launch("com.sankuai.meituan"), frameSeq = frame.seq)
                    else -> Decision(action = AgentAction.Finish, reply = "已打开美团", frameSeq = frame.seq)
                }
            }
        }
        val actuator = object : Actuator {
            val attempted = mutableListOf<AgentAction>()
            override fun execute(action: AgentAction): ExecutionResult {
                attempted += action
                return if (action is AgentAction.Launch && action.packageName == "com.meituan.android") {
                    ExecutionResult(false, "无法打开目标应用：com.meituan.android")
                } else {
                    ExecutionResult(true)
                }
            }
            override fun releaseAll() = Unit
        }
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 5, stuckThreshold = 3, frameTimeoutMs = 10),
            frames = frames,
            observer = observer,
            decider = decider,
            actuator = actuator,
            feedback = FakeFeedback(),
            stop = HardStopController(),
        )
        val result = runtime.run("打开美团")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, result.status)
        assertEquals("已打开美团", result.reply)
        assertTrue(observedSummaries[1]?.contains("启动应用失败") == true)

        val tapFailRuntime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 5, stuckThreshold = 3, frameTimeoutMs = 10),
            frames = frames,
            observer = FakeObserver(UiSnapshot("com.sankuai.meituan", allowedPackage = true)),
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ): Decision = Decision(action = AgentAction.Tap(500, 500), frameSeq = frame.seq)
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction): ExecutionResult = ExecutionResult(false, "外设断开")
                override fun releaseAll() = Unit
            },
            feedback = FakeFeedback(),
            stop = HardStopController(),
        )
        val tapFail = tapFailRuntime.run("点击")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_EXECUTION, tapFail.status)
    }

    @Test
    fun `harness skills execute list_apps, remember, read_screen and tap_element end to end`() {
        var nextSeq = 0L
        val frames = object : FrameSource {
            override fun latest(): AgentFrame {
                nextSeq++
                return AgentFrame(nextSeq, "b64-$nextSeq", "same-digest", nextSeq * 100L)
            }
            override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame = latest()
        }
        val observer = FakeObserver(UiSnapshot("com.sankuai.meituan", allowedPackage = true))
        val remembered = mutableMapOf<String, String>()
        val toolbox = object : HarnessToolbox {
            override fun listApps(query: String): String = "- 美团：com.sankuai.meituan"
            override fun readScreen(): String = "[可点] 霸王茶姬果茶 9.9元 @(500,400)"
            override fun resolveElementCenter(target: String): Pair<Int, Int>? =
                if (target == "果茶团购") 480 to 360 else null
            override fun remember(key: String, value: String): String {
                remembered[key] = value
                return "已记住：$key=$value"
            }
            override fun resolveForegroundAppLabel(packageName: String): String = "美团"
            override fun currentTimeSummary(): String = "2026-12-07 星期一 19:00"
        }
        val seenToolOutputs = mutableListOf<String?>()
        val decider = object : Decider {
            override fun decide(
                goal: String,
                frame: AgentFrame,
                observation: ObservationView,
                memory: List<String>,
                step: Int,
            ): Decision {
                seenToolOutputs += observation.toolOutput
                return when (step) {
                    1 -> Decision(action = AgentAction.Remember("饮品偏好", "只喝果茶"), frameSeq = frame.seq)
                    2 -> Decision(action = AgentAction.ListApps("美团"), frameSeq = frame.seq)
                    3 -> Decision(action = AgentAction.ReadScreen, frameSeq = frame.seq)
                    4 -> Decision(action = AgentAction.TapElement("果茶团购"), frameSeq = frame.seq)
                    else -> Decision(action = AgentAction.Finish, reply = "找到特价果茶 9.9 元", frameSeq = frame.seq)
                }
            }
        }
        val actuator = FakeActuator()
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 10, stuckThreshold = 2, frameTimeoutMs = 10),
            frames = frames,
            observer = observer,
            decider = decider,
            actuator = actuator,
            feedback = FakeFeedback(),
            stop = HardStopController(),
            toolbox = toolbox,
        )

        val result = runtime.run("美团看看果茶团购")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, result.status)
        assertEquals("找到特价果茶 9.9 元", result.reply)
        assertEquals("只喝果茶", remembered["饮品偏好"])
        assertEquals(listOf<AgentAction>(AgentAction.Tap(480, 360)), actuator.actions)
        assertTrue(seenToolOutputs[1]?.contains("只喝果茶") == true)
        assertTrue(seenToolOutputs[2]?.contains("com.sankuai.meituan") == true)
        assertTrue(seenToolOutputs[3]?.contains("9.9元") == true)
    }

    @Test
    fun `execution limit mode enforces time budget when set to TIME`() {
        var nowMs = 0L
        var nextSeq = 0L
        val frames = object : FrameSource {
            override fun latest(): AgentFrame {
                nextSeq++
                return AgentFrame(nextSeq, "b64-$nextSeq", "d-$nextSeq", nextSeq * 100L)
            }
            override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame = latest()
        }
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(
                maxSteps = 2,
                stuckThreshold = 10,
                frameTimeoutMs = 10,
                limitMode = ExecutionLimitMode.TIME,
                maxDurationMs = 5_000L,
            ),
            frames = frames,
            observer = FakeObserver(UiSnapshot(AgentPackages.TEST_APP, allowedPackage = true)),
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ): Decision {
                    nowMs += 2_000L
                    return Decision(action = AgentAction.Tap(100, 200), frameSeq = frame.seq)
                }
            },
            actuator = FakeActuator(),
            feedback = FakeFeedback(),
            stop = HardStopController(),
            clockMs = { nowMs },
        )

        val result = runtime.run("长任务测试")
        assertEquals(LocalAgentRuntime.STATUS_MAX_TIME, result.status)
        assertEquals(3, result.stepsExecuted)
    }
}
