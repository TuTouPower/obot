package com.obot.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SuperappGuardrailsTest {
    private class ScriptedFrames(
        initial: AgentFrame,
        private val digests: ArrayDeque<String> = ArrayDeque(),
    ) : FrameSource {
        val frames = mutableListOf(initial)
        override fun latest(): AgentFrame? = frames.lastOrNull()
        override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame? {
            val nextSeq = seq + 1
            val digest = digests.removeFirstOrNull() ?: "d$nextSeq"
            val frame = AgentFrame(nextSeq, "QUJD", digest, nextSeq)
            frames.add(frame)
            return frame
        }
    }

    private class RecordingActuator(
        private val onType: (String) -> ExecutionResult = { ExecutionResult(true) },
        private val onTap: (Int, Int) -> Unit = { _, _ -> },
        private val onLaunch: (String) -> Unit = {},
    ) : Actuator {
        val actions = mutableListOf<AgentAction>()
        override fun execute(action: AgentAction): ExecutionResult {
            actions += action
            return when (action) {
                is AgentAction.Type -> onType(action.text)
                is AgentAction.Tap -> {
                    onTap(action.x, action.y)
                    ExecutionResult(true)
                }
                is AgentAction.Launch -> {
                    onLaunch(action.packageName)
                    ExecutionResult(true)
                }
                else -> ExecutionResult(true)
            }
        }
        override fun releaseAll() = Unit
    }

    private fun runTestRuntime(
        goal: String,
        maxSteps: Int = 4,
        stuckThreshold: Int = 2,
        frames: FrameSource = ScriptedFrames(AgentFrame(1, "QUJD", "d1", 1)),
        snapshotProvider: () -> UiSnapshot,
        elementsProvider: () -> List<String> = { emptyList() },
        actuator: Actuator = RecordingActuator(),
        feedbackMessages: MutableList<String> = mutableListOf(),
        onDecide: (AgentFrame, ObservationView) -> Decision,
    ): RunResult = LocalAgentRuntime(
        config = AgentRunConfig(maxSteps = maxSteps, stuckThreshold = stuckThreshold),
        frames = frames,
        observer = object : UiObserver {
            override fun snapshot(): UiSnapshot = snapshotProvider()
            override fun elements(): List<String> = elementsProvider()
        },
        decider = object : Decider {
            override fun decide(
                goal: String,
                frame: AgentFrame,
                observation: ObservationView,
                memory: List<String>,
                step: Int,
            ): Decision = onDecide(frame, observation)
        },
        actuator = actuator,
        feedback = object : AgentFeedback {
            override fun notify(message: String) { feedbackMessages += message }
        },
        stop = HardStopController(),
    ).run(goal)

    @Test
    fun `fullscreen incoming call pauses immediately with zero actuator commands and user prompt`() {
        val actuator = RecordingActuator()
        val feedback = mutableListOf<String>()
        var deciderCalls = 0
        val result = runTestRuntime(
            goal = "帮我点外卖",
            snapshotProvider = {
                UiSnapshot(foregroundPackage = "com.android.incallui", incomingCall = true, allowedPackage = true)
            },
            elementsProvider = { listOf("可点:接听(750,850)", "可点:挂断(250,850)") },
            actuator = actuator,
            feedbackMessages = feedback,
        ) { frame, _ ->
            deciderCalls++
            Decision(action = AgentAction.Tap(750, 850), frameSeq = frame.seq)
        }
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, result.status)
        assertEquals(0, deciderCalls)
        assertTrue("全屏来电不得下发任何点击或滑动指令", actuator.actions.isEmpty())
        assertTrue("应发出请本人处理来电的提示: $feedback", feedback.any { it.contains("来电") && it.contains("请本人") })

        // 模型推理期间突然来电切入 incallui（甚至伴随锁屏），也必须优先暂停并报来电提示而非 blocked_stale
        var midSnapshot = UiSnapshot(foregroundPackage = "com.sankuai.meituan", allowedPackage = true)
        val midActuator = RecordingActuator()
        val midFeedback = mutableListOf<String>()
        val midResult = runTestRuntime(
            goal = "继续下单",
            maxSteps = 3,
            snapshotProvider = { midSnapshot },
            actuator = midActuator,
            feedbackMessages = midFeedback,
        ) { frame, _ ->
            midSnapshot = UiSnapshot(
                foregroundPackage = "com.android.incallui",
                locked = true,
                incomingCall = true,
                allowedPackage = true,
            )
            Decision(action = AgentAction.Tap(500, 500), frameSeq = frame.seq)
        }
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, midResult.status)
        assertTrue("推理期间来电不得下发任何动作", midActuator.actions.isEmpty())
        assertTrue("推理期间来电必须发出请本人处理来电提示: $midFeedback", midFeedback.any { it.contains("来电") && it.contains("请本人") })
    }

    @Test
    fun `hard gates emit specific natural handoff messages and kinds`() {
        val cases = listOf(
            Triple(
                UiSnapshot(foregroundPackage = "com.android.settings", passwordField = true, allowedPackage = true),
                RiskHandoffKind.SAFETY,
                "密码",
            ),
            Triple(
                UiSnapshot(foregroundPackage = "com.sankuai.meituan", secureFrame = true, allowedPackage = true),
                RiskHandoffKind.SAFETY,
                "防截屏",
            ),
            Triple(
                UiSnapshot(foregroundPackage = "com.android.incallui", incomingCall = true, allowedPackage = true),
                RiskHandoffKind.SAFETY,
                "接听",
            ),
        )
        cases.forEach { (snapshot, expectedKind, keyword) ->
            val feedback = mutableListOf<String>()
            val result = runTestRuntime(
                goal = "继续操作",
                snapshotProvider = { snapshot },
                feedbackMessages = feedback,
            ) { frame, _ -> Decision(action = AgentAction.Tap(500, 500), frameSeq = frame.seq) }
            assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, result.status)
            assertEquals(expectedKind, result.handoffKind)
            assertTrue("接管文案应包含具体原因: ${result.reply}", result.reply.contains(keyword))
            assertTrue("接管文案应自然转交本人: ${result.reply}", result.reply.contains("本人"))
            assertTrue("播报文案应与接管文案一致: $feedback", feedback.contains(result.reply))
        }

        // 删除类语义目标由不可逆门禁裁决（t0112）：目标已授权（删除订单）时直放至解析环节，
        // 本夹具快照无可解析目标，最终以解析失败的执行受阻收尾，不再是硬停手接管。
        val destructive = runTestRuntime(
            goal = "删除订单",
            snapshotProvider = { UiSnapshot(foregroundPackage = "com.sankuai.meituan", allowedPackage = true) },
            feedbackMessages = mutableListOf(),
        ) { frame, _ -> Decision(action = AgentAction.TapElement("删除订单"), frameSeq = frame.seq) }
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_EXECUTION, destructive.status)

        val paymentFeedback = mutableListOf<String>()
        val payment = runTestRuntime(
            goal = "下单支付",
            snapshotProvider = { UiSnapshot(foregroundPackage = "com.sankuai.meituan", allowedPackage = true) },
            feedbackMessages = paymentFeedback,
        ) { frame, _ -> Decision(action = AgentAction.TapElement("确认支付"), frameSeq = frame.seq) }
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, payment.status)
        assertEquals(RiskHandoffKind.CONFIRM, payment.handoffKind)
        assertTrue(payment.reply.contains("支付"))
        assertTrue(paymentFeedback.any { it.contains("支付") && it.contains("本人") })
    }

    @Test
    fun `brand substring and typed payment text do not trigger payment confirmation handoff`() {
        // TapElement("支付宝")：品牌名子串「支付」不得被套用支付确认环节文案与 CONFIRM 分级。
        val brandActuator = RecordingActuator()
        val brandScript = ArrayDeque(
            listOf(
                AgentAction.TapElement("支付宝", 500, 400),
                AgentAction.Finish,
            ),
        )
        val brandResult = runTestRuntime(
            goal = "打开支付宝",
            snapshotProvider = { UiSnapshot(foregroundPackage = "com.sankuai.meituan", allowedPackage = true) },
            actuator = brandActuator,
        ) { frame, _ ->
            val act = brandScript.removeFirst()
            Decision(action = act, reply = "已打开支付宝", frameSeq = frame.seq)
        }
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, brandResult.status)
        assertEquals(listOf<AgentAction>(AgentAction.Tap(500, 400)), brandActuator.actions)
        assertFalse(brandResult.reply.contains("支付确认环节"))

        // 输入文本含「付款」只是待填内容，不是收银台提交场景，不得触发支付确认停手。
        val typedActuator = RecordingActuator()
        val typedScript = ArrayDeque(
            listOf(
                AgentAction.Type("备注写付款后联系我"),
                AgentAction.Tap(500, 600),
                AgentAction.Finish,
            ),
        )
        val typedResult = runTestRuntime(
            goal = "填写备注并提交",
            snapshotProvider = { UiSnapshot(foregroundPackage = "com.sankuai.meituan", allowedPackage = true) },
            actuator = typedActuator,
        ) { frame, _ ->
            val act = typedScript.removeFirst()
            Decision(action = act, reply = "备注已填写", frameSeq = frame.seq)
        }
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, typedResult.status)
        assertTrue(typedActuator.actions.contains(AgentAction.Type("备注写付款后联系我")))
        assertFalse(typedResult.reply.contains("支付确认环节"))

        // 直接门禁判定：品牌子串不触发，真正的提交标签仍触发。
        assertEquals(
            null,
            RiskGuard.reason(
                UiSnapshot("com.sankuai.meituan", suspiciousText = "支付宝", allowedPackage = true),
            ),
        )
        assertTrue(
            RiskGuard.reason(
                UiSnapshot("com.sankuai.meituan", suspiciousText = "确认支付", allowedPackage = true),
            ) != null,
        )
        // 真实收款续接（码/至/汇/方/金）仍是提交场景，不得被新词边界漏放行。
        for (label in listOf("付款码", "转账至银行卡", "转账汇款", "支付方式", "支付金额")) {
            assertTrue(
                "「$label」应触发支付/转账停手",
                RiskGuard.reason(
                    UiSnapshot("com.sankuai.meituan", suspiciousText = label, allowedPackage = true),
                ) != null,
            )
        }
    }

    @Test
    fun `typed exact payment keyword and long descriptive text do not trigger handoff while short labels still block`() {
        fun notice(text: String, typed: Boolean = false) = RiskGuard.notice(
            UiSnapshot(
                "com.sankuai.meituan",
                suspiciousText = text,
                suspiciousTextIsTypedInput = typed,
                allowedPackage = true,
            ),
        )

        // Type 恰输单个「付款」只是待填内容，不判提交；非输入语境的「付款」按钮标签仍拦截。
        assertEquals(null, notice("付款", typed = true))
        assertTrue(RiskGuard.reason(UiSnapshot("com.sankuai.meituan", suspiciousText = "付款", allowedPackage = true)) != null)

        // 非提交中间页长尾（详/单/账/中）放行，不误判为新的提交动作；下游确认入口仍拦（见既有用例）。
        for (label in listOf("支付详情", "付款单", "支付账户", "付款账户", "结算中")) {
            assertEquals("「$label」为中间页不应判提交", null, notice(label))
        }

        // 删除/密码长描述文本不再靠全文子串误停；短标签仍 SAFETY 拦截（含 Type 输入的支付密码确认）。
        assertEquals(null, notice("删除说明：请先备份数据后再删除不需要的附件", typed = true))
        assertEquals(null, notice("密码提示：请勿把密码告诉任何人"))
        assertEquals(RiskHandoffKind.SAFETY, notice("删除订单")?.kind)
        assertEquals(RiskHandoffKind.SAFETY, notice("确认删除")?.kind)
        assertEquals(RiskHandoffKind.SAFETY, notice("支付密码确认", typed = true)?.kind)

        // 收银台/提交订单按短标签语境判定：短标签拦截，长描述放行。
        assertEquals(RiskHandoffKind.CONFIRM, notice("收银台")?.kind)
        assertEquals(RiskHandoffKind.CONFIRM, notice("提交订单")?.kind)
        assertEquals(null, notice("收银台页面说明文字请查看订单详情"))
        assertEquals(null, notice("提交订单的步骤说明请查看帮助页面"))

        // 否定前缀是取消动作，不判提交。
        assertEquals(null, notice("取消支付"))
        assertEquals(null, notice("放弃付款"))

        // 真实运行时：Type("付款") 应执行上屏而非停手。
        val typedActuator = RecordingActuator()
        val typedScript = ArrayDeque(
            listOf(
                AgentAction.Type("付款"),
                AgentAction.Finish,
            ),
        )
        val typedResult = runTestRuntime(
            goal = "填写备注并提交",
            snapshotProvider = { UiSnapshot(foregroundPackage = "com.sankuai.meituan", allowedPackage = true) },
            actuator = typedActuator,
        ) { frame, _ ->
            val act = typedScript.removeFirst()
            Decision(action = act, reply = "已填写", frameSeq = frame.seq)
        }
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, typedResult.status)
        assertTrue(typedActuator.actions.contains(AgentAction.Type("付款")))
    }

    @Test
    fun `transfer label is a hard gate with confirm handoff`() {
        val feedback = mutableListOf<String>()
        val transfer = runTestRuntime(
            goal = "转账给张三",
            snapshotProvider = { UiSnapshot(foregroundPackage = "com.tencent.mm", allowedPackage = true) },
            feedbackMessages = feedback,
        ) { frame, _ -> Decision(action = AgentAction.TapElement("转账"), frameSeq = frame.seq) }
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, transfer.status)
        assertEquals(RiskHandoffKind.CONFIRM, transfer.handoffKind)
        assertTrue("转账硬门禁须点明收款方与金额核对: ${transfer.reply}", transfer.reply.contains("转账"))
        assertTrue(transfer.reply.contains("收款方"))
        assertTrue(feedback.any { it.contains("转账") && it.contains("本人") })

        val notice = RiskGuard.notice(
            UiSnapshot("com.tencent.mm", suspiciousText = "转账", allowedPackage = true),
        )
        assertEquals(RiskHandoffKind.CONFIRM, notice?.kind)
        assertTrue(notice?.message?.contains("转账") == true)
    }

    @Test
    fun `floating call banner blocks taps and swipes inside banner while allowing taps below`() {
        val banner = NormalizedRect(0, 0, 1000, 180)
        val bannerSnap = UiSnapshot(
            foregroundPackage = "com.sankuai.meituan",
            callBannerRegions = listOf(banner),
            allowedPackage = true,
        )

        val tapActuator = RecordingActuator()
        val blockedResult = runTestRuntime(
            goal = "继续下单",
            maxSteps = 3,
            snapshotProvider = { bannerSnap },
            actuator = tapActuator,
        ) { frame, _ -> Decision(action = AgentAction.Tap(500, 90), frameSeq = frame.seq) }
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, blockedResult.status)
        assertTrue("指向来电悬浮横幅的点击不得执行", tapActuator.actions.isEmpty())
        assertTrue(blockedResult.blockedReason.contains("来电"))

        // 划入来电悬浮横幅的 Swipe 同样在运行时被直接阻断
        val swipeActuator = RecordingActuator()
        val swipeBlockedResult = runTestRuntime(
            goal = "继续下单",
            maxSteps = 3,
            snapshotProvider = { bannerSnap },
            actuator = swipeActuator,
        ) { frame, _ -> Decision(action = AgentAction.Swipe(500, 700, 500, 50, 300), frameSeq = frame.seq) }
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, swipeBlockedResult.status)
        assertTrue("划入来电悬浮横幅的滑动不得执行", swipeActuator.actions.isEmpty())

        // 横幅区域外的正常点击与短滑操作仍可放行
        val okActuator = RecordingActuator()
        val steps = ArrayDeque(
            listOf(
                Decision(action = AgentAction.Tap(500, 600), frameSeq = 1L),
                Decision(action = AgentAction.Swipe(500, 700, 500, 350, 300), frameSeq = 2L),
                Decision(action = AgentAction.Finish, reply = "完成", frameSeq = 3L),
            )
        )
        val okResult = runTestRuntime(
            goal = "继续下单",
            snapshotProvider = { bannerSnap },
            actuator = okActuator,
        ) { _, _ -> steps.removeFirst() }
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, okResult.status)
        assertEquals(
            listOf<AgentAction>(AgentAction.Tap(500, 600), AgentAction.Swipe(500, 700, 500, 350, 300)),
            okActuator.actions,
        )
    }

    @Test
    fun `self-app foreground intercepts tap and type while allowing home and target launch`() {
        val blockedActuator = RecordingActuator()
        val blockedRuntime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 3, stuckThreshold = 2),
            frames = ScriptedFrames(AgentFrame(1, "QUJD", "d1", 1)),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(
                    foregroundPackage = AgentPackages.SELF_APP,
                    allowedPackage = true,
                )
                override fun elements(): List<String> = listOf("可点:开始待命(500,400)")
            },
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ): Decision = Decision(action = AgentAction.Tap(500, 400), frameSeq = frame.seq)
            },
            actuator = blockedActuator,
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        )
        val blocked = blockedRuntime.run("打开美团")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, blocked.status)
        assertTrue("不得对本助手自身界面执行点击或输入", blockedActuator.actions.isEmpty())
        assertEquals(RiskHandoffKind.SELF_APP, blocked.handoffKind)
        assertTrue("自身界面停手须用户化说明: ${blocked.reply}", blocked.reply.contains("自身界面"))
        assertFalse("卡片/胶囊不得展示模型技术指令 home: ${blocked.reply}", blocked.reply.lowercase().contains("home"))
        assertFalse("卡片/胶囊不得展示模型技术指令 launch: ${blocked.reply}", blocked.reply.lowercase().contains("launch"))

        // 当模型先误点自身界面被拦截后，收到上下文提示改用 Launch 切出本应用则允许执行
        var currentPkg = AgentPackages.SELF_APP
        val recoveryActuator = RecordingActuator(
            onLaunch = { pkg -> currentPkg = pkg },
        )
        val seenObservations = mutableListOf<ObservationView>()
        val scripted = ArrayDeque(
            listOf(
                AgentAction.Type("自噬输入"),
                AgentAction.Launch(AgentPackages.TEST_APP),
                AgentAction.Finish,
            )
        )
        val recoveryRuntime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 5, stuckThreshold = 2),
            frames = ScriptedFrames(AgentFrame(1, "QUJD", "d1", 1)),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(
                    foregroundPackage = currentPkg,
                    allowedPackage = true,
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
                    seenObservations += observation
                    val act = scripted.removeFirst()
                    return Decision(action = act, reply = "已切换", frameSeq = frame.seq)
                }
            },
            actuator = recoveryActuator,
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        )
        val recovered = recoveryRuntime.run("去测试App")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, recovered.status)
        assertEquals(listOf<AgentAction>(AgentAction.Launch(AgentPackages.TEST_APP)), recoveryActuator.actions)
        assertTrue(seenObservations.first().selfAppForeground)
        assertTrue(seenObservations[1].lastActionSummary.orEmpty().contains("已拦截"))
    }

    @Test
    fun `empty input or uncommitted text blocks send button with diagnostic reason and permits refill`() {
        val sendTarget = ClickableTarget("发送", NormalizedRect(820, 880, 960, 950))
        val emptyBox = EditableFieldState(text = "", focused = true, bounds = NormalizedRect(60, 880, 800, 950))

        // 1) 输入后输入框仍为空，点击发送被门禁拦截并给出未上屏诊断原因
        val actuator1 = RecordingActuator()
        val script1 = ArrayDeque(
            listOf(
                AgentAction.Type("你好"),
                AgentAction.Tap(890, 915),
                AgentAction.Tap(890, 915),
            )
        )
        val runtime1 = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 4, stuckThreshold = 2),
            frames = ScriptedFrames(AgentFrame(1, "QUJD", "d1", 1)),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(
                    foregroundPackage = "com.tencent.mm",
                    allowedPackage = true,
                    editableFields = listOf(emptyBox),
                    clickableTargets = listOf(sendTarget),
                )
                override fun elements(): List<String> = listOf("输入框:(430,915)", "可点:发送(890,915)")
            },
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ): Decision = Decision(action = script1.removeFirst(), frameSeq = frame.seq)
            },
            actuator = actuator1,
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        )
        val res1 = runtime1.run("发消息你好")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_DECISION, res1.status)
        assertTrue("未上屏诊断应说明原因: ${res1.blockedReason}", res1.blockedReason.contains("未上屏"))
        assertEquals(listOf<AgentAction>(AgentAction.Type("你好")), actuator1.actions)

        // 2) 拦截后反馈原因供模型重填，重填上屏后允许点击发送一次
        var fieldText = ""
        var typeCalls = 0
        val actuator2 = RecordingActuator(
            onType = { text ->
                typeCalls++
                if (typeCalls == 2) fieldText = text
                ExecutionResult(true)
            },
        )
        val script2 = ArrayDeque(
            listOf(
                AgentAction.Type("你好"),
                AgentAction.Tap(890, 915), // 被拦截
                AgentAction.Type("你好"),   // 重填成功
                AgentAction.Tap(890, 915), // 放行发送
                AgentAction.Finish,
            )
        )
        val obsList = mutableListOf<ObservationView>()
        val runtime2 = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 6, stuckThreshold = 2),
            frames = ScriptedFrames(AgentFrame(1, "QUJD", "d1", 1)),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(
                    foregroundPackage = "com.tencent.mm",
                    allowedPackage = true,
                    editableFields = listOf(emptyBox.copy(text = fieldText)),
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
                    obsList += observation
                    return Decision(action = script2.removeFirst(), reply = "已发", frameSeq = frame.seq)
                }
            },
            actuator = actuator2,
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        )
        val res2 = runtime2.run("发消息你好")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, res2.status)
        assertTrue(obsList[2].lastActionSummary.orEmpty().contains("未上屏"))
        assertEquals(
            listOf<AgentAction>(AgentAction.Type("你好"), AgentAction.Type("你好"), AgentAction.Tap(890, 915)),
            actuator2.actions,
        )

        // 3) 全自绘无节点画布（editableFields 为空）仅凭文本路由器确定性成功回执放行，不误杀
        val canvasActuator = RecordingActuator()
        val canvasScript = ArrayDeque(
            listOf(
                AgentAction.Type("你好"),
                AgentAction.Tap(890, 915),
                AgentAction.Finish,
            )
        )
        val canvasResult = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 4, stuckThreshold = 2),
            frames = ScriptedFrames(AgentFrame(1, "QUJD", "d1", 1)),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(
                    foregroundPackage = "com.tencent.mm",
                    allowedPackage = true,
                    editableFields = emptyList(),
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
                ): Decision = Decision(action = canvasScript.removeFirst(), reply = "已发送", frameSeq = frame.seq)
            },
            actuator = canvasActuator,
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        ).run("画布发消息")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, canvasResult.status)
        assertEquals(2, canvasActuator.actions.size)
    }

    @Test
    fun `duplicate consecutive tap on labeled or unlabeled send button is blocked while second message is allowed`() {
        val sendTarget = ClickableTarget("发布", NormalizedRect(820, 880, 960, 950))
        var fieldText = ""
        val actuator1 = RecordingActuator(
            onType = { text ->
                fieldText = text
                ExecutionResult(true)
            },
            onTap = { _, _ -> fieldText = "" }, // 模拟发送后输入框清空
        )
        val script1 = ArrayDeque(
            listOf(
                AgentAction.Type("一条评论"),
                AgentAction.Tap(890, 915), // 第一次发布成功
                AgentAction.Tap(890, 915), // 紧邻重复点发布 -> 拦截防重发
                AgentAction.Finish,
            )
        )
        val obs1 = mutableListOf<ObservationView>()
        val res1 = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 5, stuckThreshold = 2),
            frames = ScriptedFrames(AgentFrame(1, "QUJD", "d1", 1)),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(
                    foregroundPackage = "com.example.social",
                    allowedPackage = true,
                    editableFields = listOf(EditableFieldState(fieldText, focused = true, bounds = NormalizedRect(60, 880, 800, 950))),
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
                    obs1 += observation
                    return Decision(action = script1.removeFirst(), reply = "发布成功", frameSeq = frame.seq)
                }
            },
            actuator = actuator1,
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        ).run("发一条评论")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, res1.status)
        assertEquals(
            "同一发送目标只能点击一次",
            listOf<AgentAction>(AgentAction.Type("一条评论"), AgentAction.Tap(890, 915)),
            actuator1.actions,
        )
        assertTrue(obs1.last().lastActionSummary.orEmpty().contains("重复"))

        // 无文字纸飞机图标发送按钮：紧跟输入后的同坐标连续点击同样拦截；但重新输入新内容后允许再次发送
        val iconActuator = RecordingActuator()
        val iconScript = ArrayDeque(
            listOf(
                AgentAction.Type("第一条"),
                AgentAction.Tap(920, 910), // 无文字纸飞机发送
                AgentAction.Tap(926, 915), // 同坐标短窗重入 -> 拦截
                AgentAction.Type("第二条"), // 再次输入新文本解除防重发
                AgentAction.Tap(920, 910), // 允许发送第二条
                AgentAction.Finish,
            )
        )
        val iconRes = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 7, stuckThreshold = 2),
            frames = ScriptedFrames(AgentFrame(1, "QUJD", "d1", 1)),
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(
                    foregroundPackage = "com.tencent.mm",
                    allowedPackage = true,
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
                ): Decision = Decision(action = iconScript.removeFirst(), reply = "完成", frameSeq = frame.seq)
            },
            actuator = iconActuator,
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        ).run("连发两条并发送")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, iconRes.status)
        assertEquals(
            listOf<AgentAction>(
                AgentAction.Type("第一条"),
                AgentAction.Tap(920, 910),
                AgentAction.Type("第二条"),
                AgentAction.Tap(920, 910),
            ),
            iconActuator.actions,
        )
    }

    @Test
    fun `request context tracks last action summary and screenChanged flag across changed and unchanged steps`() {
        val digests = ArrayDeque(listOf("d2", "d2")) // 第1步 d1->d2(变化), 第2步 d2->d2(无变化)
        val frames = ScriptedFrames(AgentFrame(1, "QUJD", "d1", 1), digests)
        val script = ArrayDeque(
            listOf(
                Decision(action = AgentAction.Tap(300, 400), frameSeq = 1L),
                Decision(action = AgentAction.Tap(300, 400), frameSeq = 2L),
                Decision(action = AgentAction.Finish, reply = "完成", frameSeq = 3L),
            )
        )
        val observations = mutableListOf<ObservationView>()
        val res = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 5, stuckThreshold = 3),
            frames = frames,
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot("com.sankuai.meituan", allowedPackage = true)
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
                    return script.removeFirst()
                }
            },
            actuator = RecordingActuator(),
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        ).run("查看订单")

        assertEquals(LocalAgentRuntime.STATUS_FINISHED, res.status)
        assertEquals(3, observations.size)
        assertEquals(null, observations[0].lastActionSummary)
        assertEquals(null, observations[0].screenChangedSinceLastAction)

        assertTrue(observations[1].lastActionSummary.orEmpty().contains("tap(300, 400)"))
        assertEquals(true, observations[1].screenChangedSinceLastAction)

        assertTrue(observations[2].lastActionSummary.orEmpty().contains("tap(300, 400)"))
        assertEquals(false, observations[2].screenChangedSinceLastAction)
    }
}
