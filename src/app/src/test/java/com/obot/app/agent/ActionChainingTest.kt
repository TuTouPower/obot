package com.obot.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionChainingTest {
    private class ChainFrames(initial: AgentFrame) : FrameSource {
        val frames = mutableListOf(initial)
        override fun latest(): AgentFrame? = frames.lastOrNull()
        override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame? {
            val nextSeq = seq + 1
            val next = AgentFrame(nextSeq, "QUJD", "d$nextSeq", nextSeq)
            frames.add(next)
            return next
        }
    }

    private class RecordingActuator(
        private val onExecute: (AgentAction) -> ExecutionResult = { ExecutionResult(true) },
    ) : Actuator {
        val actions = mutableListOf<AgentAction>()
        override fun execute(action: AgentAction): ExecutionResult {
            actions += action
            return onExecute(action)
        }
        override fun releaseAll() = Unit
    }

    @Test
    fun `single VLM turn executes deterministic 3-step chain tap-type-submit with t051 presend verification`() {
        var focused = false
        var boxText = ""
        val actuator = RecordingActuator { action ->
            when (action) {
                is AgentAction.Tap -> {
                    if (action.x == 400 && action.y == 300) focused = true
                    ExecutionResult(true)
                }
                is AgentAction.Type -> {
                    boxText = action.text
                    ExecutionResult(true)
                }
                else -> ExecutionResult(true)
            }
        }
        val boxBounds = NormalizedRect(100, 260, 700, 340)
        val sendTarget = ClickableTarget("提交", NormalizedRect(780, 260, 950, 340))
        val script = ArrayDeque(
            listOf(
                Decision(
                    actions = listOf(
                        AgentAction.Tap(400, 300),
                        AgentAction.Type("外卖少辣"),
                        AgentAction.Tap(860, 300),
                    ),
                    thought = "点击输入框并填入备注后提交",
                    frameSeq = 1L,
                ),
                Decision(action = AgentAction.Finish, reply = "已提交", frameSeq = 2L),
            )
        )
        var deciderCalls = 0
        val res = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 4, stuckThreshold = 2),
            frames = ChainFrames(AgentFrame(1, "QUJD", "d1", 1)),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(
                    foregroundPackage = "com.sankuai.meituan",
                    allowedPackage = true,
                    editableFields = listOf(EditableFieldState(boxText, focused = focused, bounds = boxBounds)),
                    clickableTargets = listOf(sendTarget),
                )
                override fun elements(): List<String> = emptyList()
            },
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ): Decision {
                    deciderCalls++
                    return script.removeFirst()
                }
            },
            actuator = actuator,
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        ).run("备注少辣并提交")

        assertEquals(LocalAgentRuntime.STATUS_FINISHED, res.status)
        assertEquals("仅应请求 1 轮连发 + 1 轮确认完成", 2, deciderCalls)
        assertEquals(
            listOf<AgentAction>(
                AgentAction.Tap(400, 300),
                AgentAction.Type("外卖少辣"),
                AgentAction.Tap(860, 300),
            ),
            actuator.actions,
        )
    }

    @Test
    fun `chain aborts immediately before unfocused Type or on foreground jump, risk, hard stop, or failed step`() {
        // 1) 后续步骤为 Type 时，若前序点击未令可编辑输入框聚焦，必须立即中止剩余步骤并在下一轮重取帧决策
        val unfocusedActuator = RecordingActuator()
        val unfocusedScript = ArrayDeque(
            listOf(
                Decision(
                    actions = listOf(
                        AgentAction.Tap(400, 300),
                        AgentAction.Type("未聚焦输入"),
                        AgentAction.Tap(860, 300),
                    ),
                    frameSeq = 1L,
                ),
                Decision(action = AgentAction.Finish, reply = "重新决策", frameSeq = 2L),
            )
        )
        val observations = mutableListOf<ObservationView>()
        val unfocusedRes = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 4, stuckThreshold = 2),
            frames = ChainFrames(AgentFrame(1, "QUJD", "d1", 1)),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(
                    foregroundPackage = "com.sankuai.meituan",
                    allowedPackage = true,
                    editableFields = listOf(EditableFieldState("", focused = false, bounds = NormalizedRect(100, 260, 700, 340))),
                    clickableTargets = listOf(ClickableTarget("提交", NormalizedRect(780, 260, 950, 340))),
                )
                override fun elements(): List<String> = emptyList()
            },
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ): Decision {
                    observations += observation
                    return unfocusedScript.removeFirst()
                }
            },
            actuator = unfocusedActuator,
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        ).run("测试聚焦门禁")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, unfocusedRes.status)
        assertEquals(listOf<AgentAction>(AgentAction.Tap(400, 300)), unfocusedActuator.actions)
        assertTrue(observations[1].lastActionSummary.orEmpty().contains("聚焦"))

        // 2) 连发中途前台包名跳变，立即中止后续步骤并带新帧重入下一轮决策
        var fgPkg = "com.example.shop"
        val jumpActuator = RecordingActuator {
            if (it is AgentAction.Tap && it.x == 100) fgPkg = "com.example.browser"
            ExecutionResult(true)
        }
        val jumpScript = ArrayDeque(
            listOf(
                Decision(
                    actions = listOf(
                        AgentAction.Tap(100, 200),
                        AgentAction.Tap(200, 300),
                        AgentAction.Tap(300, 400),
                    ),
                    frameSeq = 1L,
                ),
                Decision(action = AgentAction.Finish, reply = "新页面处理完", frameSeq = 2L),
            )
        )
        val jumpObs = mutableListOf<ObservationView>()
        val jumpRes = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 4, stuckThreshold = 2),
            frames = ChainFrames(AgentFrame(1, "QUJD", "d1", 1)),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(fgPkg, allowedPackage = true)
                override fun elements(): List<String> = emptyList()
            },
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ): Decision {
                    jumpObs += observation
                    return jumpScript.removeFirst()
                }
            },
            actuator = jumpActuator,
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        ).run("跨页连发中止")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, jumpRes.status)
        assertEquals(listOf<AgentAction>(AgentAction.Tap(100, 200)), jumpActuator.actions)
        assertEquals("com.example.browser", jumpObs[1].foregroundPackage)

        // 3) 连发中途出现锁屏/高风险（如密码框或来电），立即阻断剩余步骤返回 STATUS_BLOCKED_RISK
        var riskSnap = UiSnapshot("com.example.shop", allowedPackage = true)
        val riskActuator = RecordingActuator {
            riskSnap = riskSnap.copy(passwordField = true)
            ExecutionResult(true)
        }
        val riskRes = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 3, stuckThreshold = 2),
            frames = ChainFrames(AgentFrame(1, "QUJD", "d1", 1)),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = riskSnap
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
                    actions = listOf(AgentAction.Tap(100, 200), AgentAction.Type("123456"), AgentAction.Tap(500, 500)),
                    frameSeq = frame.seq,
                )
            },
            actuator = riskActuator,
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        ).run("高风险连发中止")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, riskRes.status)
        assertEquals(listOf<AgentAction>(AgentAction.Tap(100, 200)), riskActuator.actions)

        // 4) 连发中途触发急停，立即返回 STATUS_STOPPED 且不执行后续步骤
        val stop = HardStopController()
        val stopActuator = RecordingActuator {
            stop.trigger()
            ExecutionResult(true)
        }
        val stopRes = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 3, stuckThreshold = 2),
            frames = ChainFrames(AgentFrame(1, "QUJD", "d1", 1)),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot("com.example.shop", allowedPackage = true)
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
                    actions = listOf(AgentAction.Tap(100, 200), AgentAction.Tap(300, 400)),
                    frameSeq = frame.seq,
                )
            },
            actuator = stopActuator,
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = stop,
        ).run("急停连发中止")
        assertEquals(LocalAgentRuntime.STATUS_STOPPED, stopRes.status)
        assertEquals(listOf<AgentAction>(AgentAction.Tap(100, 200)), stopActuator.actions)

        // 5) 前序动作执行失败，立即中止剩余步骤并返回 STATUS_BLOCKED_EXECUTION
        val failActuator = RecordingActuator { action ->
            if (action is AgentAction.Tap && action.x == 200) ExecutionResult(false, "坐标失败")
            else ExecutionResult(true)
        }
        val failRes = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 3, stuckThreshold = 2),
            frames = ChainFrames(AgentFrame(1, "QUJD", "d1", 1)),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot("com.example.shop", allowedPackage = true)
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
                    actions = listOf(AgentAction.Tap(100, 200), AgentAction.Tap(200, 300), AgentAction.Tap(300, 400)),
                    frameSeq = frame.seq,
                )
            },
            actuator = failActuator,
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        ).run("失败连发中止")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_EXECUTION, failRes.status)
        assertEquals(listOf<AgentAction>(AgentAction.Tap(100, 200), AgentAction.Tap(200, 300)), failActuator.actions)

        // 6) 连发中显式锁屏与中段 Type 命中高风险关键词，立即终止剩余步骤并返回 STATUS_BLOCKED_RISK
        var lockedMidChain = false
        val lockActuator = RecordingActuator {
            lockedMidChain = true
            ExecutionResult(true)
        }
        val lockRes = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 3, stuckThreshold = 2),
            frames = ChainFrames(AgentFrame(1, "QUJD", "d1", 1)),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot("com.example.shop", locked = lockedMidChain, allowedPackage = true)
                override fun elements(): List<String> = emptyList()
            },
            decider = object : Decider {
                override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int) =
                    Decision(actions = listOf(AgentAction.Tap(100, 200), AgentAction.Tap(200, 300)), frameSeq = frame.seq)
            },
            actuator = lockActuator,
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        ).run("锁屏中止")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, lockRes.status)
        assertEquals(listOf<AgentAction>(AgentAction.Tap(100, 200)), lockActuator.actions)

        val riskWordActuator = RecordingActuator()
        val riskWordRes = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 3, stuckThreshold = 2),
            frames = ChainFrames(AgentFrame(1, "QUJD", "d1", 1)),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot("com.example.shop", allowedPackage = true)
                override fun elements(): List<String> = emptyList()
            },
            decider = object : Decider {
                override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int) =
                    Decision(actions = listOf(AgentAction.Tap(100, 200), AgentAction.Type("支付密码确认")), frameSeq = frame.seq)
            },
            actuator = riskWordActuator,
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        ).run("中段敏感词拦截")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, riskWordRes.status)
        assertEquals(listOf<AgentAction>(AgentAction.Tap(100, 200)), riskWordActuator.actions)
    }

    @Test
    fun `chain enforces runtime max truncation, mid-chain recoverable presend block, terminal Finish, and canvas focus adjacency`() {
        // 1) 运行时直接收到超过 4 步的 actions 时兜底截断只执行前 4 步，第 2 轮完成
        val truncateActuator = RecordingActuator()
        val truncateObs = mutableListOf<ObservationView>()
        val truncateScript = ArrayDeque(
            listOf(
                Decision(
                    actions = listOf(
                        AgentAction.Tap(100, 100),
                        AgentAction.Tap(200, 100),
                        AgentAction.Tap(300, 100),
                        AgentAction.Tap(400, 100),
                        AgentAction.Tap(500, 100),
                    ),
                    frameSeq = 1L,
                ),
                Decision(actions = listOf(AgentAction.Tap(600, 100), AgentAction.Finish), reply = "连发结束", frameSeq = 2L),
            )
        )
        val truncateRes = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 4, stuckThreshold = 2),
            frames = ChainFrames(AgentFrame(1, "QUJD", "d1", 1)),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot("com.example.shop", allowedPackage = true)
                override fun elements(): List<String> = emptyList()
            },
            decider = object : Decider {
                override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision {
                    truncateObs += observation
                    return truncateScript.removeFirst()
                }
            },
            actuator = truncateActuator,
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        ).run("运行时截断与末尾Finish并提交")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, truncateRes.status)
        assertEquals("连发结束", truncateRes.reply)
        assertEquals(
            listOf<AgentAction>(
                AgentAction.Tap(100, 100),
                AgentAction.Tap(200, 100),
                AgentAction.Tap(300, 100),
                AgentAction.Tap(400, 100),
                AgentAction.Tap(600, 100),
            ),
            truncateActuator.actions,
        )
        assertTrue(truncateObs[1].lastActionSummary.orEmpty().contains("上限"))

        // 2) 连发中段 `Type` 未上屏触发 t051 可恢复防呆拦截，AbortAndReadback 中止 `提交` 并重入第 2 轮重填完成
        var fieldFocused = false
        var fieldText = ""
        var typeCalls = 0
        val guardActuator = RecordingActuator { action ->
            when (action) {
                is AgentAction.Tap -> {
                    if (action.x == 400) fieldFocused = true
                    ExecutionResult(true)
                }
                is AgentAction.Type -> {
                    typeCalls++
                    if (typeCalls == 1) ExecutionResult(true, reason = "写入失败", textCommitted = false)
                    else {
                        fieldText = action.text
                        ExecutionResult(true, textCommitted = true)
                    }
                }
                else -> ExecutionResult(true)
            }
        }
        val guardObs = mutableListOf<ObservationView>()
        val guardScript = ArrayDeque(
            listOf(
                Decision(
                    actions = listOf(AgentAction.Tap(400, 300), AgentAction.Type("外卖备注"), AgentAction.Tap(860, 300)),
                    frameSeq = 1L,
                ),
                Decision(
                    actions = listOf(AgentAction.Type("外卖备注"), AgentAction.Tap(860, 300)),
                    frameSeq = 2L,
                ),
                Decision(action = AgentAction.Finish, reply = "补填发送成功", frameSeq = 3L),
            )
        )
        val guardRes = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 5, stuckThreshold = 3),
            frames = ChainFrames(AgentFrame(1, "QUJD", "d1", 1)),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(
                    foregroundPackage = "com.sankuai.meituan",
                    allowedPackage = true,
                    editableFields = listOf(EditableFieldState(fieldText, focused = fieldFocused, bounds = NormalizedRect(100, 260, 700, 340))),
                    clickableTargets = listOf(ClickableTarget("提交", NormalizedRect(780, 260, 950, 340))),
                )
                override fun elements(): List<String> = emptyList()
            },
            decider = object : Decider {
                override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision {
                    guardObs += observation
                    return guardScript.removeFirst()
                }
            },
            actuator = guardActuator,
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        ).run("连发中段未上屏防误发并提交")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, guardRes.status)
        assertEquals(
            listOf<AgentAction>(
                AgentAction.Tap(400, 300),
                AgentAction.Type("外卖备注"),
                AgentAction.Type("外卖备注"),
                AgentAction.Tap(860, 300),
            ),
            guardActuator.actions,
        )
        assertTrue(guardObs[1].lastActionSummary.orEmpty().contains("未上屏"))

        // 3) 无可编辑节点画布下，Tap -> Swipe -> Type 因中间插入 Swipe 而拒绝 Type，Tap -> Wait -> Type 允许
        val emptyCanvasSnap = UiSnapshot("com.example.canvas", allowedPackage = true, editableFields = emptyList())
        assertEquals(
            false,
            ActionChaining.isTypeTargetReady(
                emptyCanvasSnap,
                listOf(AgentAction.Tap(200, 200), AgentAction.Swipe(200, 600, 200, 200, 300)),
            ),
        )
        assertEquals(
            true,
            ActionChaining.isTypeTargetReady(
                emptyCanvasSnap,
                listOf(AgentAction.Tap(200, 200), AgentAction.Wait(100)),
            ),
        )
    }
}
