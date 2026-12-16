package com.obot.app.agent

import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo
import com.obot.app.service.ObservationIndexer
import com.obot.app.service.ObservedNode
import com.obot.app.service.ObservedWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class StationPickerObservationTest {
    private val pkg = "com.obot.testapp"

    @Test
    fun `same package page change and overlay request a screenshot but small updates stay text only`() {
        val home = page("首页", listOf("出发", "到达", "查询"))
        val picker = page("选择站点", listOf("南京站", "北京站", "天津站"))
        val overlay = window(listOf(node("选择日期", 150, 360, 450, 410)), active = false)
        assertEquals(ObservationTier.STRUCTURE_AND_IMAGE, observeAfter(home, picker).tier)
        assertEquals(ObservationTier.STRUCTURE_AND_IMAGE, observeAfter(home, index(home + overlay)).tier)
        assertEquals(ObservationTier.STRUCTURE_ONLY, observeAfter(home, page("首页", listOf("出发", "到达", "查询", "刷新完成"))).tier)
    }

    @Test
    fun `truncated list keeps search field and requests a screenshot`() {
        val rows = (1..56).map { node("站点 $it", 80, 150 + it * 12, 860, 161 + it * 12) }
        val search = node("搜索站点", 80, 880, 860, 940, editable = true)
        val picker = index(listOf(window(rows + search)), maxNodes = 4)
        assertTrue(picker.formattedText.contains("搜索站点"))
        assertEquals(53, picker.omittedCount)
        val complete = index(listOf(window(rows.take(3))))
        assertEquals(ObservationTier.STRUCTURE_AND_IMAGE, observeAfter(complete, picker).tier)
    }

    @Test
    fun `duplicate station labels require reference and expose both horizontal positions`() {
        val indexed = index(listOf(window(listOf(
            node("南京", 120, 250, 410, 320),
            node("南京", 650, 250, 930, 320),
        ))))
        val toolbox = object : HarnessToolbox {
            override fun resolveTarget(target: String): TargetResolution = ElementTargetResolver.resolve(target, indexed.elements)
        }
        val refused = SemanticActionResolver.resolve(AgentAction.TapElement("南 京", 265, 285), toolbox)
        assertTrue("折叠文本也必须拒绝歧义目标: $refused", refused is SemanticResolution.Failed)
        val exactRefused = SemanticActionResolver.resolve(AgentAction.TapElement("南京", 265, 285), toolbox)
        assertTrue("无空格纯文本精确命中多个同名控件也必须拒绝: $exactRefused", exactRefused is SemanticResolution.Failed)
        val hint = (refused as SemanticResolution.Failed).error.hint
        assertTrue(hint.contains("@1") && hint.contains("左") && hint.contains("@2") && hint.contains("右"))
        assertTrue("消歧错误须带候选方位坐标: $hint", hint.contains("(265,285)") && hint.contains("(790,285)"))
        val exact = SemanticActionResolver.resolve(AgentAction.TapElement("@2"), toolbox) as SemanticResolution.Resolved
        assertEquals(AgentAction.Tap(790, 285), exact.action)
        assertTrue(indexed.formattedText.contains("左") && indexed.formattedText.contains("右"))
    }

    private fun observeAfter(before: List<ObservedWindow>, after: List<ObservedWindow>): ObservationView =
        observeAfter(index(before), index(after))

    private fun observeAfter(before: List<ObservedWindow>, after: IndexedObservation): ObservationView =
        observeAfter(index(before), after)

    private fun observeAfter(before: IndexedObservation, after: IndexedObservation): ObservationView {
        var current = before
        val requests = mutableListOf<ObservationView>()
        LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 2, stuckThreshold = 3),
            frames = object : FrameSource {
                override fun latest() = AgentFrame(1, "old", "before", 1)
                override fun waitNewerThan(seq: Long, timeoutMs: Long) = AgentFrame(seq + 1, "new", "after", 2)
            },
            observer = object : UiObserver {
                override fun snapshot() = UiSnapshot(pkg, allowedPackage = true)
                override fun observeIndexed() = current
                override fun elements() = current.elements.map { it.label }
            },
            decider = object : Decider {
                override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision {
                    requests += observation
                    val action = if (step == 1) AgentAction.Tap(500, 500) else AgentAction.Finish(FinishStatus.BLOCKED)
                    return Decision(action = action, frameSeq = frame.seq)
                }
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction): ExecutionResult {
                    current = after
                    return ExecutionResult(true)
                }

                override fun releaseAll() = Unit
            },
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        ).run("切换到站点选择页")
        assertEquals(2, requests.size)
        return requests.last()
    }

    private fun page(title: String, labels: List<String>) = listOf(window(
        listOf(node(title, 200, 30, 800, 95)) + labels.mapIndexed { i, label ->
            node(label, 100, 250 + i * 100, 850, 320 + i * 100)
        },
    ))

    private fun window(nodes: List<ObservedNode>, active: Boolean = true) =
        ObservedWindow(AccessibilityWindowInfo.TYPE_APPLICATION, active, pkg, nodes = nodes)

    private fun index(windows: List<ObservedWindow>, maxNodes: Int = 48) =
        ObservationIndexer.buildIndexedObservation(windows, 1000, 1000, maxNodes = maxNodes)

    private fun node(label: String, left: Int, top: Int, right: Int, bottom: Int, editable: Boolean = false) =
        ObservedNode(label, Rect(left, top, right, bottom), clickable = true, editable = editable, password = false)
}
