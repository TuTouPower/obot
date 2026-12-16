package com.obot.app.agent

import android.graphics.Rect
import com.obot.app.service.ObservedNode
import com.obot.app.service.ObservedWindow
import com.obot.app.service.ObservationIndexer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], qualifiers = "w1080dp-h2400dp-mdpi")
class HarnessAntiRepeatAndFinishTest {

    private fun buildObs(
        pkg: String = "com.sankuai.meituan",
        topTitle: String = "商品页",
        labels: List<String> = listOf("去结算", "外层商品卡", "返回"),
        editableText: String? = null,
    ): IndexedObservation {
        val nodes = mutableListOf(
            ObservedNode(
                label = topTitle,
                bounds = Rect(200, 60, 700, 130),
                clickable = false,
                editable = false,
                password = false,
            ),
            ObservedNode(
                label = "返回",
                bounds = Rect(30, 50, 140, 130),
                clickable = true,
                editable = false,
                password = false,
            ),
        )
        labels.filter { it != "返回" }.forEachIndexed { i, text ->
            val top = 420 + i * 240
            nodes += ObservedNode(
                label = text,
                bounds = Rect(100, top, 960, top + 160),
                clickable = true,
                editable = false,
                password = false,
            )
        }
        if (editableText != null) {
            nodes += ObservedNode(
                label = editableText,
                actualText = editableText,
                bounds = Rect(100, 250, 820, 360),
                clickable = true,
                editable = true,
                password = false,
                focused = true,
            )
        }
        val win = ObservedWindow(
            type = android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION,
            isActive = true,
            packageName = pkg,
            bounds = Rect(0, 0, 1080, 2400),
            nodes = nodes,
        )
        return ObservationIndexer.buildIndexedObservation(
            windows = listOf(win),
            screenWidth = 1080,
            screenHeight = 2400,
        )
    }

    @Test
    fun `rejected finish settles the preceding swipe before deciding again`() {
        assertRejectedChainedFinishReadsBack(AgentAction.Swipe(500, 750, 500, 350, 300))
    }

    @Test
    fun `rejected finish settles the preceding tap before deciding again`() {
        assertRejectedChainedFinishReadsBack(AgentAction.Tap(500, 700))
    }

    @Test
    fun `rejected finish delivers readback even when the preceding tap reaches the stall threshold`() {
        assertRejectedChainedFinishReadsBack(AgentAction.Tap(500, 700), screenChanged = false)
    }

    private fun assertRejectedChainedFinishReadsBack(action: AgentAction, screenChanged: Boolean = true) {
        val first = AgentFrame(1L, "original", "before", 100L)
        val newer = if (screenChanged) AgentFrame(2L, "updated", "after", 200L) else first.copy(seq = 2L)
        val validationError = buildObs(topTitle = "地址编辑", labels = listOf("保存地址", "手机号格式错误"))
        var current = if (screenChanged) buildObs(topTitle = "地址编辑", labels = listOf("保存地址")) else validationError
        val requests = mutableListOf<Pair<AgentFrame, ObservationView>>()
        val waits = mutableListOf<Long>()
        var captures = 0
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 2, stuckThreshold = if (screenChanged) 3 else 1),
            frames = object : FrameSource {
                override fun latest(): AgentFrame {
                    captures++
                    return first
                }

                override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame {
                    waits += seq
                    return newer
                }
            },
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(foregroundPackage = current.foregroundPackage, allowedPackage = true)
                override fun elements(): List<String> = current.elements.map { it.label }
                override fun observeIndexed(): IndexedObservation = current
            },
            decider = object : Decider {
                override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision {
                    requests += frame to observation
                    return if (step == 1) {
                        Decision(actions = listOf(action, AgentAction.Finish(FinishStatus.SUCCESS, "地址已保存")), frameSeq = frame.seq)
                    } else {
                        Decision(action = AgentAction.Finish(FinishStatus.BLOCKED, "需要修正手机号"), frameSeq = frame.seq)
                    }
                }
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction): ExecutionResult {
                    current = validationError
                    return ExecutionResult(true)
                }

                override fun releaseAll() = Unit
            },
            feedback = object : AgentFeedback {
                override fun notify(message: String) = Unit
            },
            stop = HardStopController(),
        )

        val result = runtime.run("保存新收货地址")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED_BLOCKED, result.status)
        assertEquals(listOf(action), result.actions)
        assertEquals(listOf(first.seq), waits)
        assertEquals(1, captures)
        assertEquals(listOf(first, newer), requests.map { it.first })
        val readback = requests.last().second
        val expectedReceipt = if (screenChanged) "手机号格式错误" else "无变化"
        val expectedTier = if (screenChanged) StepOutcomeTier.PROGRESSED else StepOutcomeTier.NO_CHANGE
        assertEquals(screenChanged, readback.screenChangedSinceLastAction)
        assertTrue(readback.lastReceiptSummary.orEmpty().contains(expectedReceipt))
        assertTrue(readback.toolOutput.orEmpty().contains("终态复核未通过"))
        assertEquals(expectedTier, readback.lastOutcomeTier)
        assertEquals(!screenChanged, readback.avoidActions.any { it.contains("tap(500,700)") })
        val recorded = readback.recentSteps.single()
        assertEquals(readback.lastOutcomeTier, recorded.outcomeTier)
        assertEquals(readback.lastReceiptSummary, recorded.receiptSummary)
        assertTrue(recorded.actionSummary.contains(ActionChaining.formatAction(action)))
    }

    @Test
    fun `AC-002 4-tier outcome and code avoid guard`() {
        val base = buildObs(labels = listOf("提交领券", "外层卡片容器", "返回"))
        val adObs = buildObs(pkg = "com.android.browser", topTitle = "广告落地页", labels = listOf("立即下载游戏"))
        val loadingObs = buildObs(topTitle = "商品页", labels = listOf("正在加载...", "请稍候"))
        val nextObs = buildObs(topTitle = "领券详情", labels = listOf("满30减8已领取", "去使用"))

        // 1) 四档状态判定：progressed / wrong_page / no_change / uncertain
        val noChangeDiff = ObservationDiffer.compute(AgentAction.Tap(400, 500), "com.sankuai.meituan", base, "d1", "com.sankuai.meituan", base, "d1")
        assertEquals(
            StepOutcomeTier.NO_CHANGE,
            StepOutcomeClassifier.classify(AgentAction.Tap(400, 500), "com.sankuai.meituan", "com.sankuai.meituan", afterObs = base, diff = noChangeDiff),
        )

        val wrongPageDiff = ObservationDiffer.compute(AgentAction.Tap(400, 500), "com.sankuai.meituan", base, "d1", "com.android.browser", adObs, "d2")
        assertEquals(
            StepOutcomeTier.WRONG_PAGE,
            StepOutcomeClassifier.classify(AgentAction.Tap(400, 500), "com.sankuai.meituan", "com.android.browser", afterObs = adObs, diff = wrongPageDiff),
        )

        val uncertainDiff = ObservationDiffer.compute(AgentAction.Tap(400, 500), "com.sankuai.meituan", base, "d1", "com.sankuai.meituan", loadingObs, "d3")
        assertEquals(
            StepOutcomeTier.UNCERTAIN,
            StepOutcomeClassifier.classify(AgentAction.Tap(400, 500), "com.sankuai.meituan", "com.sankuai.meituan", afterObs = loadingObs, diff = uncertainDiff),
        )

        val progressedDiff = ObservationDiffer.compute(AgentAction.Tap(400, 500), "com.sankuai.meituan", base, "d1", "com.sankuai.meituan", nextObs, "d4")
        assertEquals(
            StepOutcomeTier.PROGRESSED,
            StepOutcomeClassifier.classify(AgentAction.Tap(400, 500), "com.sankuai.meituan", "com.sankuai.meituan", afterObs = nextObs, diff = progressedDiff),
        )

        // 2) 代码级 AvoidGuard：近 4 步高频重复拦截、有推进 swipe 豁免、系统返回无效改点左上角返回、连续纯等待上限 2 次
        val guard = AvoidGuard()
        val swipeUp = AgentAction.Swipe(500, 720, 500, 360, 350).withSemantic(SwipeDirection.UP, SwipeMagnitude.SHORT, null)
        repeat(3) {
            guard.recordStepOutcome(swipeUp, swipeUp, "com.sankuai.meituan", StepOutcomeTier.PROGRESSED)
        }
        assertTrue("连续有新内容推进的同向 swipe 必须豁免，不得误入 avoid 黑名单", guard.evaluateBeforeExecute(swipeUp, swipeUp, "com.sankuai.meituan") == null)

        guard.recordStepOutcome(AgentAction.Back, AgentAction.Back, "com.sankuai.meituan", StepOutcomeTier.NO_CHANGE)
        val backIntercept = guard.evaluateBeforeExecute(AgentAction.Back, AgentAction.Back, "com.sankuai.meituan")
        assertNotNull("系统返回无变化后原样重发 Back 必须被代码硬拦截", backIntercept)
        assertTrue("系统返回失败须指引改点左上角返回/关闭控件: ${backIntercept!!.switchGuidance}", backIntercept.switchGuidance.contains("左上角"))

        guard.recordStepOutcome(AgentAction.Wait(300), AgentAction.Wait(300), "com.sankuai.meituan", StepOutcomeTier.UNCERTAIN)
        guard.recordStepOutcome(AgentAction.Wait(300), AgentAction.Wait(300), "com.sankuai.meituan", StepOutcomeTier.UNCERTAIN)
        val thirdWaitIntercept = guard.evaluateBeforeExecute(AgentAction.Wait(300), AgentAction.Wait(300), "com.sankuai.meituan")
        assertNotNull("连续第 3 次纯等待必须被硬拦截（上限 2 次）", thirdWaitIntercept)

        // 3) LocalAgentRuntime 端到端：点击某目标 no_change -> 下一轮注入 avoid 清单；模型若原样重试被执行前硬拦截（不触发物理点击）并提示切换动作族；换点外层卡片后放行成功
        var currentObs = base
        var seq = 0L
        var physicalExecutions = 0
        val seenAvoidLists = mutableListOf<List<String>>()
        val seenSummaries = mutableListOf<String?>()

        val toolbox = object : HarnessToolbox {
            override fun resolveTarget(target: String): TargetResolution =
                ElementTargetResolver.resolve(target, currentObs.elements)
        }

        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 6, stuckThreshold = 4),
            frames = object : FrameSource {
                override fun latest(): AgentFrame {
                    seq++
                    return AgentFrame(seq, "Q", "d-$seq", seq * 300L)
                }

                override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame = latest()
            },
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(foregroundPackage = "com.sankuai.meituan", allowedPackage = true)
                override fun elements(): List<String> = currentObs.elements.map { it.label }
                override fun observeIndexed(): IndexedObservation = currentObs
            },
            decider = object : Decider {
                override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision {
                    seenAvoidLists += observation.avoidActions
                    seenSummaries += observation.lastActionSummary
                    return when (step) {
                        1 -> Decision(action = AgentAction.TapElement("提交领券"), frameSeq = frame.seq)
                        2 -> Decision(action = AgentAction.TapElement("提交领券"), frameSeq = frame.seq) // 固执原样重试 -> 应被代码拦截不调 actuator
                        3 -> Decision(action = AgentAction.TapElement("外层卡片容器"), frameSeq = frame.seq) // 换招 -> 放行并推进页面
                        else -> Decision(action = AgentAction.Finish(FinishStatus.SUCCESS, "已领券"), reply = "已领券", frameSeq = frame.seq)
                    }
                }
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction): ExecutionResult {
                    physicalExecutions++
                    val outerCard = base.elements.first { it.label == "外层卡片容器" }
                    if (action is AgentAction.Tap && action.y == outerCard.centerY) {
                        currentObs = nextObs
                    }
                    return ExecutionResult(true)
                }

                override fun releaseAll() = Unit
            },
            feedback = object : AgentFeedback {
                override fun notify(message: String) = Unit
            },
            stop = HardStopController(),
            toolbox = toolbox,
        )

        val res = runtime.run("领取商品优惠券")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, res.status)
        assertEquals("第 2 步原样重复动作必须在调用 actuator 前被代码硬拦截，总物理执行仅 2 次（第1步与第3步）", 2, physicalExecutions)
        assertTrue("第 2 步观察必须携带提交领券的 avoid 禁令: ${seenAvoidLists[1]}", seenAvoidLists[1].any { it.contains("提交领券") })
        assertTrue("第 3 步应收到切换动作族指引: ${seenSummaries[2]}", seenSummaries[2].orEmpty().contains("外层卡片") || seenSummaries[2].orEmpty().contains("滑动"))
    }

    @Test
    fun `AC-003 pre-completion finish consistency check`() {
        // 1) 零动作纯聊天问答：第 1 步直接 finish(success) 正常放行
        val chatFrame = AgentFrame(1L, "Q", "chat-1", 100L)
        val chatObs = buildObs()
        val chatRuntime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 3, stuckThreshold = 2),
            frames = object : FrameSource {
                override fun latest(): AgentFrame = chatFrame
                override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame = chatFrame
            },
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(foregroundPackage = "com.sankuai.meituan", allowedPackage = true)
                override fun elements(): List<String> = chatObs.elements.map { it.label }
                override fun observeIndexed(): IndexedObservation = chatObs
            },
            decider = object : Decider {
                override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision =
                    Decision(action = AgentAction.Finish(FinishStatus.SUCCESS, "今天天气晴朗"), reply = "今天天气晴朗", frameSeq = frame.seq)
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction): ExecutionResult = ExecutionResult(true)
                override fun releaseAll() = Unit
            },
            feedback = object : AgentFeedback {
                override fun notify(message: String) = Unit
            },
            stop = HardStopController(),
        )
        val chatRes = chatRuntime.run("你好，今天天气怎么样")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, chatRes.status)
        assertEquals(0, chatRes.stepsExecuted)

        // 2) 存在未确认上屏输入时抢答 finish(success) -> 被终态复核拦回，模型补齐有效输入并提交后正常结案
        var formObs = buildObs(topTitle = "填写备注", labels = listOf("确认提交"), editableText = "")
        var seq = 0L
        var inputShouldLand = false
        val interceptedReasons = mutableListOf<String>()
        val unlandedRuntime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 6, stuckThreshold = 3),
            frames = object : FrameSource {
                override fun latest(): AgentFrame {
                    seq++
                    return AgentFrame(seq, "Q", "f-$seq", seq * 300L)
                }

                override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame = latest()
            },
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(foregroundPackage = "com.sankuai.meituan", allowedPackage = true)
                override fun elements(): List<String> = formObs.elements.map { it.label }
                override fun observeIndexed(): IndexedObservation = formObs
            },
            decider = object : Decider {
                override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision {
                    if (observation.lastActionSummary?.contains("终态复核未通过") == true) {
                        interceptedReasons += observation.lastActionSummary
                    }
                    return when (step) {
                        1 -> Decision(action = AgentAction.Type("不要香菜"), frameSeq = frame.seq) // 未上屏
                        2 -> Decision(action = AgentAction.Finish(FinishStatus.SUCCESS, "已填好并提交备注"), reply = "已填好并提交备注", frameSeq = frame.seq) // 抢答 -> 被拦回
                        3 -> {
                            inputShouldLand = true
                            Decision(action = AgentAction.Type(text = "不要香菜", clearFirst = true, submit = true), frameSeq = frame.seq)
                        }
                        else -> Decision(action = AgentAction.Finish(FinishStatus.SUCCESS, "备注已确认提交"), reply = "备注已确认提交", frameSeq = frame.seq)
                    }
                }
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction): ExecutionResult {
                    if (action is AgentAction.Type) {
                        return if (!inputShouldLand) {
                            ExecutionResult(ok = true, reason = "回读不一致", textCommitted = false)
                        } else {
                            formObs = buildObs(topTitle = "订单页", labels = listOf("备注：不要香菜", "去支付"))
                            ExecutionResult(ok = true, reason = "回读一致并已提交", textCommitted = true)
                        }
                    }
                    return ExecutionResult(true)
                }

                override fun releaseAll() = Unit
            },
            feedback = object : AgentFeedback {
                override fun notify(message: String) = Unit
            },
            stop = HardStopController(),
        )
        val recoveredRes = unlandedRuntime.run("填写不要香菜并提交备注")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, recoveredRes.status)
        assertTrue("第 2 步抢答 finish(success) 必须被终态复核拦截: $interceptedReasons", interceptedReasons.isNotEmpty())
        assertEquals("备注已确认提交", recoveredRes.reply)

        // 3) 表单校验报错页持续抢答 finish(success) 直至达步数上限：必须转为受阻/部分完成，绝不谎报 STATUS_FINISHED
        var errSeq = 0L
        var errReadbacks = 0
        val errorFormObs = buildObs(topTitle = "地址编辑", labels = listOf("手机号格式不正确，请重新输入", "保存地址"), editableText = "123")
        val errorFormRuntime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 3, stuckThreshold = 3),
            frames = object : FrameSource {
                override fun latest(): AgentFrame {
                    errSeq++
                    return AgentFrame(errSeq, "Q", "e-$errSeq", errSeq * 300L)
                }

                override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame {
                    errReadbacks++
                    return latest()
                }
            },
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(foregroundPackage = "com.sankuai.meituan", allowedPackage = true)
                override fun elements(): List<String> = errorFormObs.elements.map { it.label }
                override fun observeIndexed(): IndexedObservation = errorFormObs
            },
            decider = object : Decider {
                override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision =
                    if (step == 1) {
                        Decision(action = AgentAction.Tap(500, 700), frameSeq = frame.seq)
                    } else {
                        Decision(action = AgentAction.Finish(FinishStatus.SUCCESS, "地址已保存"), reply = "地址已保存", frameSeq = frame.seq)
                    }
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction): ExecutionResult = ExecutionResult(true)
                override fun releaseAll() = Unit
            },
            feedback = object : AgentFeedback {
                override fun notify(message: String) = Unit
            },
            stop = HardStopController(),
        )
        val errRes = errorFormRuntime.run("保存新收货地址")
        assertEquals("只有点击需要回读，单步 Finish 被拒不等待新帧", 1, errReadbacks)
        assertFalse("存在表单报错且上一步无变化时绝不得误报 STATUS_FINISHED: ${errRes.status}", errRes.status == LocalAgentRuntime.STATUS_FINISHED)
        assertTrue(
            "达到步数上限时应转为明确受阻或部分完成: ${errRes.status}",
            errRes.status == LocalAgentRuntime.STATUS_FINISHED_BLOCKED || errRes.status == LocalAgentRuntime.STATUS_FINISHED_PARTIAL,
        )
    }
}
