package com.obot.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** t0143：跨页乒乓循环熔断与薄帧稳定采样。 */
class CoordinateCycleThinGateTest {

    @Test
    fun `ledger detects alternating page cycle`() {
        val ledger = StepMemoryLedger()
        assertFalse(ledger.recordPageSignature("sig-home"))
        assertFalse(ledger.recordPageSignature("sig-list"))
        assertFalse(ledger.recordPageSignature("sig-home"))
        assertFalse(ledger.recordPageSignature("sig-list"))
        assertFalse(ledger.recordPageSignature("sig-home"))
        assertTrue("首页↔列表严格交替满六步应判定循环", ledger.recordPageSignature("sig-list"))
        assertTrue(ledger.pageCycleDetected)
    }

    @Test
    fun `same page repetition alone is not a cycle`() {
        val ledger = StepMemoryLedger()
        repeat(8) { step ->
            assertFalse("同页重复不应判循环 step=$step", ledger.recordPageSignature("sig-only"))
        }
        assertFalse(ledger.pageCycleDetected)
    }

    @Test
    fun `scrolling distinct signatures never cycle and signatures outside tail six do not count`() {
        val ledger = StepMemoryLedger()
        val distinct = (1..8).map { "sig-$it" }
        distinct.forEach { assertFalse(ledger.recordPageSignature(it)) }
        // 尾部六步之外旧签名不计数：重新出现只进入尾部六步计 1 次，不构成交替模式
        assertFalse(ledger.recordPageSignature("sig-1"))
        assertFalse(ledger.recordPageSignature("sig-1"))
        assertFalse(ledger.pageCycleDetected)
        assertFalse(ledger.recordPageSignature(null))
        assertFalse(ledger.recordPageSignature(""))
    }

    @Test
    fun `tail alternation does not trigger until reformed in last six`() {
        val ledger = StepMemoryLedger()
        val sequence = listOf(
            "A", "B", "A", // 首轮交替未满模式
            "C", "D", "E", "F", "G", "H", // 间隔填充使首轮 AB 不在尾部六步内
            "A", "B", "A", "B", "A", // 重新交替：尾部六步内尚未满六步模式
        )
        sequence.forEachIndexed { idx, sig ->
            assertFalse("第 ${idx + 1} 步不应判定 sig=$sig", ledger.recordPageSignature(sig))
        }
        assertFalse(ledger.pageCycleDetected)
        assertTrue("尾部六步内重新形成 ABABAB 应判定", ledger.recordPageSignature("B"))
        assertTrue(ledger.pageCycleDetected)
        assertTrue(ledger.pageCycleEvidence.contains("×3"))
    }

    // ---- 薄帧稳定采样（运行时链级） ----

    private class FakeFrames(initial: AgentFrame) : FrameSource {
        val frames = mutableListOf(initial)
        override fun latest(): AgentFrame? = frames.lastOrNull()
        override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame? {
            val frame = AgentFrame(seq + 1, "b64", "d${frames.size + 1}", seq + 1)
            frames += frame
            return frame
        }
    }

    private class SequenceObserver(
        var snapshot: UiSnapshot,
        private val indexedSequence: List<IndexedObservation>,
    ) : UiObserver {
        var indexedCalls = 0
        override fun snapshot(): UiSnapshot = snapshot
        override fun observeIndexed(): IndexedObservation? =
            indexedSequence[minOf(indexedCalls++, indexedSequence.lastIndex)]
        override fun elements(): List<String> = emptyList()
    }

    private class RecordingDecider(private val script: MutableList<Decision>) : Decider {
        val observations = mutableListOf<ObservationView>()
        var calls = 0
        override fun decide(
            goal: String,
            frame: AgentFrame,
            observation: ObservationView,
            memory: List<String>,
            step: Int,
        ): Decision {
            calls++
            observations += observation
            return script.removeAt(0).copy(frameSeq = frame.seq)
        }
    }

    private class RecordingActuator : Actuator {
        val actions = mutableListOf<AgentAction>()
        override fun execute(action: AgentAction): ExecutionResult {
            actions += action
            return ExecutionResult(true, "")
        }
        override fun releaseAll() = Unit
    }

    private class NoopFeedback : AgentFeedback {
        override fun notify(message: String) = Unit
    }

    private fun indexedOf(vararg labels: String): IndexedObservation = IndexedObservation(
        foregroundPackage = "com.example.app",
        elements = labels.mapIndexed { idx, label ->
            IndexedElement(
                ref = "@${idx + 1}",
                index = idx + 1,
                zone = ScreenZone.CONTENT,
                role = "可点",
                label = label,
                centerX = 100,
                centerY = 200,
                bounds = NormalizedRect(50, 150, 200, 250),
                clickable = true,
                editable = false,
                password = false,
            )
        },
        formattedText = labels.joinToString("\n"),
    )

    private fun thinRuntime(
        indexedSequence: List<IndexedObservation>,
        script: MutableList<Decision> = mutableListOf(
            Decision(action = AgentAction.Tap(100, 200)),
            Decision(action = AgentAction.Finish, reply = "完成"),
        ),
    ): Triple<LocalAgentRuntime, RecordingActuator, RecordingDecider> {
        val snapshot = UiSnapshot(
            foregroundPackage = "com.example.app",
            allowedPackage = true,
            clickableTargets = listOf(ClickableTarget("确认", NormalizedRect(50, 150, 200, 250))),
        )
        val actuator = RecordingActuator()
        val decider = RecordingDecider(script)
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(5, 3, frameTimeoutMs = 2000),
            frames = FakeFrames(AgentFrame(1, "b64", "d1", 1)),
            observer = SequenceObserver(snapshot, indexedSequence),
            decider = decider,
            actuator = actuator,
            feedback = NoopFeedback(),
            stop = HardStopController(),
        )
        return Triple(runtime, actuator, decider)
    }

    @Test
    fun `thin frame forces image tier for model decision`() {
        val thin = indexedOf("加载中", "占位甲", "占位乙", "进度条")
        val normal = indexedOf("确认", "取消", "标题甲", "标题乙", "底部甲", "底部乙")
        val (runtime, actuator, decider) = thinRuntime(listOf(thin, normal))
        val result = runtime.run("打开页面")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, result.status)
        assertEquals(2, decider.calls)
        assertTrue(decider.observations.first().thinTextFrame)
        assertFalse("复帧后第二观察应已非薄帧", decider.observations[1].thinTextFrame)
        assertEquals(
            ObservationTier.STRUCTURE_AND_IMAGE,
            decider.observations.first().tier,
        )
        assertEquals(listOf<AgentAction>(AgentAction.Tap(100, 200)), actuator.actions)
    }

    @Test
    fun `runtime scrolling distinct pages does not cycle`() {
        val distinct = (1..8).map { page ->
            indexedOf("页面${page}甲", "页面${page}乙", "页面${page}丙", "页面${page}丁", "页面${page}戊", "页面${page}己")
        }
        val (runtime, actuator, decider) = thinRuntime(
            distinct,
            mutableListOf(
                Decision(action = AgentAction.Tap(100, 200)),
                Decision(action = AgentAction.Tap(120, 200)),
                Decision(action = AgentAction.Finish, reply = "完成"),
            ),
        )
        val result = runtime.run("逐页查看")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, result.status)
        assertEquals(2, actuator.actions.size)
        assertEquals(3, decider.calls)
    }

    private class AlwaysTapDecider : Decider {
        val observations = mutableListOf<ObservationView>()
        var calls = 0
        override fun decide(
            goal: String,
            frame: AgentFrame,
            observation: ObservationView,
            memory: List<String>,
            step: Int,
        ): Decision {
            calls++
            observations += observation
            // 逐次变化坐标，避免防重复门禁把恒定点按判为重复动作（本用例测停滞/循环收尾）。
            return Decision(action = AgentAction.Tap(100 + calls * 10, 200), frameSeq = frame.seq)
        }
    }

    @Test
    fun `persistent thin frame stalls out by stagnation not script`() {
        val thin = indexedOf("加载中", "占位甲", "占位乙", "进度条")
        val snapshot = UiSnapshot(
            foregroundPackage = "com.example.app",
            allowedPackage = true,
            clickableTargets = listOf(ClickableTarget("确认", NormalizedRect(50, 150, 200, 250))),
        )
        val actuator = RecordingActuator()
        val decider = AlwaysTapDecider()
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(10, 3, frameTimeoutMs = 2000),
            frames = FakeFrames(AgentFrame(1, "b64", "d1", 1)),
            observer = SequenceObserver(snapshot, listOf(thin)),
            decider = decider,
            actuator = actuator,
            feedback = NoopFeedback(),
            stop = HardStopController(),
        )
        val result = runtime.run("打开页面")
        assertEquals(LocalAgentRuntime.STATUS_STOPPED_STUCK, result.status)
        assertTrue(decider.observations.first().thinTextFrame)
        assertEquals(
            ObservationTier.STRUCTURE_AND_IMAGE,
            decider.observations.first().tier,
        )
        // 防重复门禁可能先于停滞阈值收敛：下发次数有界（1..3）且未无限循环即满足收尾语义。
        assertTrue("持续薄帧下发应有界：${actuator.actions.size}", actuator.actions.size in 1..3)
    }

    private class FlipObserver(
        var snapshot: UiSnapshot,
        val home: IndexedObservation,
        val list: IndexedObservation,
    ) : UiObserver {
        var current: IndexedObservation = home
        fun flip() {
            current = if (current === home) list else home
        }
        override fun snapshot(): UiSnapshot = snapshot
        override fun observeIndexed(): IndexedObservation = current
        override fun elements(): List<String> = current.elements.map { it.label }
    }

    private class FlipActuator(val observer: FlipObserver) : Actuator {
        val actions = mutableListOf<AgentAction>()
        override fun execute(action: AgentAction): ExecutionResult {
            actions += action
            observer.flip()
            return ExecutionResult(true, "")
        }
        override fun releaseAll() = Unit
    }

    @Test
    fun `runtime terminates on alternating page cycle with evidence`() {
        val home = indexedOf("首页标题", "甲", "乙", "丙", "丁", "戊")
        val list = indexedOf("列表标题", "甲", "乙", "丙", "丁", "戊")
        val snapshot = UiSnapshot(
            foregroundPackage = "com.example.app",
            allowedPackage = true,
            clickableTargets = listOf(ClickableTarget("确认", NormalizedRect(50, 150, 200, 250))),
        )
        val observer = FlipObserver(snapshot, home, list)
        val actuator = FlipActuator(observer)
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(20, 3, frameTimeoutMs = 2000),
            frames = FakeFrames(AgentFrame(1, "b64", "d1", 1)),
            observer = observer,
            decider = AlwaysTapDecider(),
            actuator = actuator,
            feedback = NoopFeedback(),
            stop = HardStopController(),
        )
        val result = runtime.run("反复查看页面")
        assertEquals(LocalAgentRuntime.STATUS_STOPPED_STUCK, result.status)
        assertTrue("回执须含两页签名证据：${result.blockedReason}", result.blockedReason.contains("首页标题"))
        assertTrue(result.blockedReason.contains("列表标题"))
        assertTrue(result.blockedReason.contains("×3"))
        assertEquals(6, actuator.actions.size)
    }

    @Test
    fun `thin tier upgrade is isolated from entered-new-package`() {
        fun buildWith(indexed: IndexedObservation): ObservationView {
            val session = AgentLoopSession()
            session.visitedPackages.add("com.example.app")
            val runtime = AgentObservationRuntime(
                config = AgentRunConfig(maxSteps = 3, stuckThreshold = 2, riskGuardEnabled = true),
                frames = FakeFrames(AgentFrame(1, "b64", "d1", 1)),
                observer = SequenceObserver(
                    UiSnapshot("com.example.app", allowedPackage = true),
                    listOf(indexed),
                ),
                feedback = NoopFeedback(),
                stop = HardStopController(),
                toolbox = object : HarnessToolbox {},
            )
            return runtime.buildObservation(UiSnapshot("com.example.app", allowedPackage = true), session)
        }

        val thinView = buildWith(indexedOf("加载中", "占位甲", "占位乙", "进度条"))
        assertTrue(thinView.thinTextFrame)
        assertEquals(ObservationTier.STRUCTURE_AND_IMAGE, thinView.tier)

        val normalView = buildWith(indexedOf("确认", "取消", "标题甲", "标题乙", "底部甲", "底部乙"))
        assertFalse(normalView.thinTextFrame)
        assertEquals(ObservationTier.STRUCTURE_ONLY, normalView.tier)
    }

    @Test
    fun `semantic fallback out-of-range rejected before resolution`() {
        fun toolboxReturning(resolution: TargetResolution) = object : HarnessToolbox {
            override fun resolveTarget(target: String): TargetResolution = resolution
        }
        val notFound = toolboxReturning(TargetResolution.NotFound("@9", emptyList(), "无"))
        val overflow = SemanticActionResolver.resolve(AgentAction.TapElement("@9", 1200, 100), notFound)
        assertTrue(overflow is SemanticResolution.Failed)
        assertEquals(
            ActionErrorCode.COORDINATE_OUT_OF_RANGE,
            (overflow as SemanticResolution.Failed).error.code,
        )
        val negative = SemanticActionResolver.resolve(AgentAction.TapElement("@9", -5, 100), notFound)
        assertEquals(
            ActionErrorCode.COORDINATE_OUT_OF_RANGE,
            (negative as SemanticResolution.Failed).error.code,
        )
        val valid = SemanticActionResolver.resolve(AgentAction.TapElement("@9", 100, 200), notFound)
        assertEquals(
            AgentAction.Tap(100, 200),
            (valid as SemanticResolution.Resolved).action,
        )
        val matched = toolboxReturning(
            TargetResolution.Matched(IndexedElement.synthetic("删除", 100, 200), matchedBy = "exact"),
        )
        val matchedInvalid = SemanticActionResolver.resolve(AgentAction.TapElement("删除", 1200, 100), matched)
        assertEquals(
            ActionErrorCode.COORDINATE_OUT_OF_RANGE,
            (matchedInvalid as SemanticResolution.Failed).error.code,
        )
    }
}
