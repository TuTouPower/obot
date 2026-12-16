package com.obot.app.agent

import android.graphics.Rect
import com.obot.app.service.ObservedNode
import com.obot.app.service.ObservedWindow
import com.obot.app.service.ObservationIndexer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], qualifiers = "w1080dp-h2400dp-mdpi")
class HarnessSemanticActionsTest {

    private fun wrapChatResponse(payload: JSONObject): String =
        JSONObject()
            .put(
                "choices",
                org.json.JSONArray().put(
                    JSONObject().put(
                        "message",
                        JSONObject().put("content", payload.toString()),
                    ),
                ),
            )
            .toString()

    private fun sampleObservation(
        pkg: String = "com.sankuai.meituan",
        topTitle: String = "外卖店铺",
        items: List<String> = listOf("招牌奶茶", "芝士果茶", "杨枝甘露"),
        overlayLabels: List<String> = emptyList(),
    ): IndexedObservation {
        val mainNodes = mutableListOf(
            ObservedNode(
                label = topTitle,
                bounds = Rect(120, 60, 600, 140),
                clickable = false,
                editable = false,
                password = false,
            ),
        )
        items.forEachIndexed { idx, item ->
            val top = 420 + idx * 260
            mainNodes += ObservedNode(
                label = item,
                bounds = Rect(80, top, 980, top + 180),
                clickable = true,
                editable = false,
                password = false,
            )
        }
        mainNodes += ObservedNode(
            label = "规格容器",
            viewId = "com.sankuai.meituan:id/spec_scroll",
            bounds = Rect(180, 500, 900, 1700),
            clickable = false,
            editable = false,
            password = false,
        )
        val windows = mutableListOf(
            ObservedWindow(
                type = android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION,
                isActive = true,
                packageName = pkg,
                bounds = Rect(0, 0, 1080, 2400),
                nodes = mainNodes,
            ),
        )
        if (overlayLabels.isNotEmpty()) {
            windows += ObservedWindow(
                type = android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION,
                isActive = false,
                packageName = pkg,
                bounds = Rect(100, 700, 980, 1600),
                nodes = overlayLabels.mapIndexed { idx, text ->
                    ObservedNode(
                        label = text,
                        bounds = Rect(180, 800 + idx * 180, 900, 940 + idx * 180),
                        clickable = true,
                        editable = false,
                        password = false,
                    )
                },
            )
        }
        return ObservationIndexer.buildIndexedObservation(
            windows = windows,
            screenWidth = 1080,
            screenHeight = 2400,
        )
    }

    @Test
    fun `AC-001 semantic click, long_press, safe swipe trajectories, typed errors, and 3-state finish work end-to-end`() {
        val indexed = sampleObservation()
        val fruitTea = indexed.elements.first { it.label == "芝士果茶" }
        val specContainer = indexed.elements.first { it.label == "规格容器" }

        val toolbox = object : HarnessToolbox {
            override fun resolveTarget(target: String): TargetResolution =
                ElementTargetResolver.resolve(target, indexed.elements)
        }

        // 1) click 与 long_press 优先按 @编号 与文本语义落点，并保留自定义长按时长
        val parsedClick = ActionParser.parse(
            wrapChatResponse(
                JSONObject().put("frame_seq", 1)
                    .put("action", JSONObject().put("type", "click").put("target", fruitTea.ref).put("x", 900).put("y", 900)),
            ),
        )
        assertNull(parsedClick.actionError)
        val resolvedClick = SemanticActionResolver.resolve(parsedClick.action!!, toolbox)
        assertTrue(resolvedClick is SemanticResolution.Resolved)
        val clickTap = (resolvedClick as SemanticResolution.Resolved).action as AgentAction.Tap
        assertEquals(fruitTea.centerX to fruitTea.centerY, clickTap.x to clickTap.y)
        assertFalse(resolvedClick.usedCoordinateFallback)

        val parsedLongPress = ActionParser.parse(
            wrapChatResponse(
                JSONObject().put("frame_seq", 1).put(
                    "action",
                    JSONObject().put("type", "long_press")
                        .put("target", "芝 士 果 茶")
                        .put("duration_ms", 1100),
                ),
            ),
        )
        val resolvedHold = SemanticActionResolver.resolve(parsedLongPress.action!!, toolbox) as SemanticResolution.Resolved
        val holdAction = resolvedHold.action as AgentAction.LongPress
        assertEquals(fruitTea.centerX to fruitTea.centerY, holdAction.x to holdAction.y)
        assertEquals(1100, holdAction.durationMs)

        // 2) 目标未命中但提供坐标时显式按兜底坐标落点；无兜底坐标时返回含候选提示的类型化错误
        val fallbackClick = ActionParser.parse(
            wrapChatResponse(
                JSONObject().put("frame_seq", 1).put(
                    "action",
                    JSONObject().put("type", "click").put("target", "不存在按钮").put("x", 610).put("y", 520),
                ),
            ),
        )
        val resolvedFallback = SemanticActionResolver.resolve(fallbackClick.action!!, toolbox) as SemanticResolution.Resolved
        assertEquals(AgentAction.Tap(610, 520), resolvedFallback.action)
        assertTrue(resolvedFallback.usedCoordinateFallback)

        val missingNoFallback = ActionParser.parse(
            wrapChatResponse(
                JSONObject().put("frame_seq", 1).put(
                    "action",
                    JSONObject().put("type", "long_press").put("target", "芝士果茶特惠"),
                ),
            ),
        )
        val failedResolution = SemanticActionResolver.resolve(missingNoFallback.action!!, toolbox)
        assertTrue(failedResolution is SemanticResolution.Failed)
        val typedErr = (failedResolution as SemanticResolution.Failed).error
        assertEquals(ActionErrorCode.TARGET_NOT_FOUND, typedErr.code)
        assertTrue(typedErr.retryable)
        assertTrue("候选提示应包含相近元素芝士果茶: ${typedErr.hint}", typedErr.hint.contains("芝士果茶"))
        assertTrue(typedErr.candidates.any { it.contains("芝士果茶") })

        // 3) 语义化 swipe：支持方向、短滑/长滑幅度与 @编号 容器，严格避开顶栏通知区与底栏手势区
        val shortUp = ActionParser.parse(
            wrapChatResponse(
                JSONObject().put("frame_seq", 1).put(
                    "action",
                    JSONObject().put("type", "swipe").put("direction", "up").put("magnitude", "short"),
                ),
            ),
        ).action as AgentAction.Swipe
        val longUp = ActionParser.parse(
            wrapChatResponse(
                JSONObject().put("frame_seq", 1).put(
                    "action",
                    JSONObject().put("type", "swipe").put("direction", "up").put("magnitude", "long"),
                ),
            ),
        ).action as AgentAction.Swipe
        val shortSpan = kotlin.math.abs(shortUp.y1 - shortUp.y2)
        val longSpan = kotlin.math.abs(longUp.y1 - longUp.y2)
        assertTrue("短滑幅度必须严格小于半屏(<500): $shortSpan", shortSpan in 160..499)
        assertTrue("长滑幅度必须显著大于短滑: $longSpan > $shortSpan", longSpan > shortSpan && longSpan >= 500)
        listOf(shortUp, longUp).forEach { sw ->
            assertTrue("轨迹须避开顶栏(<160)与底栏(>840): $sw", sw.y1 in 160..840 && sw.y2 in 160..840)
            assertTrue("轨迹须避开左右边缘返回区: $sw", sw.x1 in 120..880 && sw.x2 in 120..880)
        }

        val containerSwipeRaw = ActionParser.parse(
            wrapChatResponse(
                JSONObject().put("frame_seq", 1).put(
                    "action",
                    JSONObject().put("type", "swipe")
                        .put("direction", "left")
                        .put("magnitude", "short")
                        .put("target", specContainer.ref),
                ),
            ),
        ).action!!
        val containerSwipe = (SemanticActionResolver.resolve(containerSwipeRaw, toolbox) as SemanticResolution.Resolved)
            .action as AgentAction.Swipe
        assertTrue(containerSwipe.x1 > containerSwipe.x2)
        assertTrue(
            "容器滑动须约束在容器与安全区内: $containerSwipe vs ${specContainer.bounds}",
            containerSwipe.x1 in specContainer.bounds.left..minOf(specContainer.bounds.right, 880) &&
                containerSwipe.x2 in maxOf(specContainer.bounds.left, 120)..specContainer.bounds.right &&
                containerSwipe.y1 in maxOf(specContainer.bounds.top, 160)..minOf(specContainer.bounds.bottom, 840),
        )

        // 4) finish 显式三态（success / partial / blocked）及非法状态类型化错误
        val invalidFinish = ActionParser.parse(
            wrapChatResponse(
                JSONObject().put("frame_seq", 1).put("action", JSONObject().put("type", "finish").put("status", "weird")),
            ),
        )
        assertEquals(ActionErrorCode.INVALID_FINISH_STATUS, invalidFinish.actionError?.code)

        fun runFinishWithStatus(statusWire: String, summary: String): RunResult {
            val decision = ActionParser.parse(
                wrapChatResponse(
                    JSONObject().put("frame_seq", 1).put(
                        "action",
                        JSONObject().put("type", "finish").put("status", statusWire).put("reply", summary),
                    ),
                ),
            )
            val frame = AgentFrame(1L, "QUJD", "d1", 100L)
            val runtime = LocalAgentRuntime(
                config = AgentRunConfig(maxSteps = 3, stuckThreshold = 2),
                frames = object : FrameSource {
                    override fun latest(): AgentFrame = frame
                    override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame = frame
                },
                observer = object : UiObserver {
                    override fun snapshot(): UiSnapshot = UiSnapshot(foregroundPackage = "com.sankuai.meituan", allowedPackage = true)
                    override fun elements(): List<String> = listOf("订单")
                },
                decider = object : Decider {
                    override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision = decision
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
            return runtime.run("查询并核对订单")
        }

        val resSuccess = runFinishWithStatus("success", "全部核对完毕")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, resSuccess.status)
        assertEquals(FinishStatus.SUCCESS, resSuccess.finishStatus)
        assertEquals("全部核对完毕", resSuccess.reply)

        val resPartial = runFinishWithStatus("partial", "已加入购物车，待选择口味")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED_PARTIAL, resPartial.status)
        assertEquals(FinishStatus.PARTIAL, resPartial.finishStatus)
        assertEquals("已加入购物车，待选择口味", resPartial.reply)

        val resBlocked = runFinishWithStatus("blocked", "店铺今日已打烊无法下单")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED_BLOCKED, resBlocked.status)
        assertEquals(FinishStatus.BLOCKED, resBlocked.finishStatus)
        assertEquals("店铺今日已打烊无法下单", resBlocked.blockedReason)
    }

    @Test
    fun `AC-003 structural delta receipt distinguishes page switch, popup, node diff, pixel-only no-change, and swipe bottom boundary`() {
        val baseObs = sampleObservation(
            pkg = "com.sankuai.meituan",
            topTitle = "茶饮列表",
            items = listOf("多肉葡萄", "芝芝莓莓", "烤黑糖波波"),
        )

        // 1) 仅像素摘要微变（轮播图/顶栏时钟跳动 digest-1 -> digest-2）但窗口与节点结构未变：如实报告结构无变化
        val pixelJitterDiff = ObservationDiffer.compute(
            action = AgentAction.Tap(400, 500),
            beforePkg = "com.sankuai.meituan",
            before = baseObs,
            beforeDigest = "digest-1",
            afterPkg = "com.sankuai.meituan",
            after = baseObs,
            afterDigest = "digest-2",
        )
        assertEquals(StructuralChangeKind.NO_STRUCTURAL_CHANGE, pixelJitterDiff.kind)
        assertFalse("仅像素微变而结构未变时不得误判为有效结构推进", pixelJitterDiff.effectiveChanged)
        assertTrue(pixelJitterDiff.summaryText.contains("结构无变化"))

        // 2) 新弹窗出现
        val popupObs = sampleObservation(
            pkg = "com.sankuai.meituan",
            topTitle = "茶饮列表",
            items = listOf("多肉葡萄", "芝芝莓莓", "烤黑糖波波"),
            overlayLabels = listOf("选择甜度与温度", "确认加入购物车"),
        )
        val popupDiff = ObservationDiffer.compute(
            action = AgentAction.Tap(400, 500),
            beforePkg = "com.sankuai.meituan",
            before = baseObs,
            beforeDigest = "digest-2",
            afterPkg = "com.sankuai.meituan",
            after = popupObs,
            afterDigest = "digest-3",
        )
        assertEquals(StructuralChangeKind.NEW_OVERLAY_OR_DIALOG, popupDiff.kind)
        assertTrue(popupDiff.effectiveChanged)
        assertTrue(popupDiff.summaryText.contains("弹窗"))

        // 3) 页面切换与应用切换
        val switchedObs = sampleObservation(
            pkg = "com.tencent.mm",
            topTitle = "微信支付确认",
            items = listOf("订单详情", "配送地址"),
        )
        val switchDiff = ObservationDiffer.compute(
            action = AgentAction.Tap(500, 800),
            beforePkg = "com.sankuai.meituan",
            before = baseObs,
            beforeDigest = "digest-3",
            afterPkg = "com.tencent.mm",
            after = switchedObs,
            afterDigest = "digest-4",
        )
        assertEquals(StructuralChangeKind.APP_OR_PAGE_SWITCH, switchDiff.kind)
        assertTrue(switchDiff.effectiveChanged)
        assertTrue(switchDiff.summaryText.contains("com.tencent.mm"))

        // 4) 同页节点增减
        val updatedItemsObs = sampleObservation(
            pkg = "com.sankuai.meituan",
            topTitle = "茶饮列表",
            items = listOf("多肉葡萄", "芝芝莓莓", "烤黑糖波波", "已选 1 件 ¥19"),
        )
        val elemDiff = ObservationDiffer.compute(
            action = AgentAction.Tap(400, 500),
            beforePkg = "com.sankuai.meituan",
            before = baseObs,
            beforeDigest = "digest-4",
            afterPkg = "com.sankuai.meituan",
            after = updatedItemsObs,
            afterDigest = "digest-5",
        )
        assertEquals(StructuralChangeKind.ELEMENTS_CHANGED, elemDiff.kind)
        assertTrue(elemDiff.effectiveChanged)
        assertTrue(elemDiff.summaryText.contains("已选 1 件"))

        // 5) 滑动到底检测：内容区首尾可见元素未更新（即便滚动条动画导致 digest 变化）明确包含到底/未命中提示；正常推进则不含到底警告
        val progressedScrollObs = sampleObservation(
            pkg = "com.sankuai.meituan",
            topTitle = "茶饮列表",
            items = listOf("芝芝莓莓", "烤黑糖波波", "满杯红柚"),
        )
        val swipeAction = AgentAction.Swipe(500, 720, 500, 360, 350)
        val progressedSwipeDiff = ObservationDiffer.compute(
            action = swipeAction,
            beforePkg = "com.sankuai.meituan",
            before = baseObs,
            beforeDigest = "digest-5",
            afterPkg = "com.sankuai.meituan",
            after = progressedScrollObs,
            afterDigest = "digest-6",
        )
        assertFalse(progressedSwipeDiff.swipeBoundarySuspected)
        assertTrue(progressedSwipeDiff.effectiveChanged)

        val bottomSwipeDiff = ObservationDiffer.compute(
            action = swipeAction,
            beforePkg = "com.sankuai.meituan",
            before = progressedScrollObs,
            beforeDigest = "digest-6",
            afterPkg = "com.sankuai.meituan",
            after = progressedScrollObs,
            afterDigest = "digest-7-scrollbar-fade",
        )
        assertTrue(bottomSwipeDiff.swipeBoundarySuspected)
        assertFalse(bottomSwipeDiff.effectiveChanged)
        assertTrue(
            "滑到底回执必须明确标注疑似到底或未命中可滚动区域: ${bottomSwipeDiff.summaryText}",
            bottomSwipeDiff.summaryText.contains("疑似已到底部或未命中可滚动区域"),
        )

        // 6) 空树回退仅视觉比对，以及 LocalAgentRuntime 完整循环将结构回执注入下一步 ObservationView
        val emptyObs = IndexedObservation(foregroundPackage = "com.game.canvas", elements = emptyList())
        val emptyDiff = ObservationDiffer.compute(
            action = AgentAction.Tap(500, 500),
            beforePkg = "com.game.canvas",
            before = emptyObs,
            beforeDigest = "g1",
            afterPkg = "com.game.canvas",
            after = emptyObs,
            afterDigest = "g2",
        )
        assertEquals(StructuralChangeKind.EMPTY_TREE_VISUAL_FALLBACK, emptyDiff.kind)
        assertTrue(emptyDiff.summaryText.contains("树空仅视觉比对"))

        var currentIndexed = progressedScrollObs
        var seq = 0L
        val observedViews = mutableListOf<ObservationView>()
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 4, stuckThreshold = 3),
            frames = object : FrameSource {
                override fun latest(): AgentFrame {
                    seq++
                    return AgentFrame(seq, "QUJD", "rt-digest-$seq", seq * 400L)
                }

                override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame = latest()
            },
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(foregroundPackage = "com.sankuai.meituan", allowedPackage = true)
                override fun elements(): List<String> = currentIndexed.elements.map { it.label }
                override fun observeIndexed(): IndexedObservation = currentIndexed
            },
            decider = object : Decider {
                override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision {
                    observedViews += observation
                    return if (step == 1) {
                        Decision(action = swipeAction, thought = "继续上滑看更多", frameSeq = frame.seq)
                    } else {
                        Decision(
                            action = AgentAction.Finish(FinishStatus.SUCCESS, "已到底部浏览完毕"),
                            reply = "已到底部浏览完毕",
                            frameSeq = frame.seq,
                        )
                    }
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
        val rtRes = runtime.run("浏览到底部")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, rtRes.status)
        assertEquals(2, observedViews.size)
        val step2Obs = observedViews[1]
        assertEquals(false, step2Obs.screenChangedSinceLastAction)
        assertNotNull(step2Obs.lastReceiptSummary)
        assertTrue(
            "下一步观察必须收到滑到底结构回执: ${step2Obs.lastReceiptSummary}",
            step2Obs.lastReceiptSummary!!.contains("疑似已到底部或未命中可滚动区域"),
        )
    }
}
