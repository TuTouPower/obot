package com.obot.app.agent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.obot.app.service.AccessibilityUiObserver
import com.obot.app.service.ObotAccessibilityService
import com.obot.app.service.ObservationIndexer
import com.obot.app.service.ObservedNode
import com.obot.app.service.ObservedWindow
import com.obot.app.service.ScreenshotScalePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [32], qualifiers = "w1080dp-h2400dp-mdpi")
class HarnessSelfDrawnListAndExtremumTest {

    private fun buildMeituanLikeHybridObservation(extraTopFilterNode: ObservedNode? = null): IndexedObservation {
        val nodes = mutableListOf(
            ObservedNode("蜜雪冰城(姜家园店)", Rect(134, 130, 908, 226), clickable = true, editable = false, password = false, viewId = "com.sankuai.meituan:id/default_text"),
            ObservedNode("返回 按钮", Rect(0, 150, 101, 206), clickable = true, editable = false, password = false, viewId = "com.sankuai.meituan:id/back_layout"),
            ObservedNode("团购", Rect(589, 262, 673, 319), clickable = false, editable = false, password = false, selected = true, viewId = "com.sankuai.meituan:id/b9h"),
            ObservedNode("", Rect(0, 338, 1080, 439), clickable = true, editable = false, password = false, viewId = "com.sankuai.meituan:id/w_c"),
            ObservedNode("姜家园", Rect(91, 375, 193, 420), clickable = true, editable = false, password = false, viewId = "com.sankuai.meituan:id/filter_name"),
            extraTopFilterNode ?: ObservedNode("综合排序", Rect(292, 375, 428, 420), clickable = true, editable = false, password = false, viewId = "com.sankuai.meituan:id/filter_name"),
            ObservedNode("", Rect(0, 338, 1080, 2330), clickable = false, editable = false, password = false, scrollable = true, viewId = "com.sankuai.meituan:id/h85"),
        )
        repeat(5) { idx ->
            val top = 440 + idx * 380
            nodes += ObservedNode("", Rect(22, top, 1058, top + 360), clickable = true, editable = false, password = false)
            nodes += ObservedNode("", Rect(403, top + 280, 596, top + 320), clickable = true, editable = false, password = false)
        }
        return ObservationIndexer.buildIndexedObservation(
            windows = listOf(ObservedWindow(AccessibilityWindowInfo.TYPE_APPLICATION, true, "com.sankuai.meituan", nodes, Rect(0, 0, 1080, 2400))),
            screenWidth = 1080,
            screenHeight = 2400,
        )
    }

    private fun renderContentPageBitmap(cardOffset: Int, topChromeColor: Int = Color.WHITE, bottomChromeColor: Int = Color.WHITE, edgeScrollbarColor: Int? = null): Bitmap {
        val bmp = Bitmap.createBitmap(720, 1600, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        canvas.drawRect(0f, 0f, 720f, 240f, Paint().apply { color = topChromeColor })
        canvas.drawRect(0f, 1400f, 720f, 1600f, Paint().apply { color = bottomChromeColor })
        for (row in 0 until 3) {
            val top = 340f + row * 340f
            val cardColor = if ((row + cardOffset) % 2 == 0) Color.BLACK else Color.LTGRAY
            canvas.drawRect(70f, top + (cardOffset % 2) * 80f, 640f, top + 200f, Paint().apply { color = cardColor })
        }
        if (edgeScrollbarColor != null) canvas.drawRect(708f, 400f, 718f, 900f, Paint().apply { color = edgeScrollbarColor })
        return bmp
    }

    @Test
    fun `AC-001 hybrid self-drawn list scroll with changed frame is not misclassified as bottom`() {
        val before = buildMeituanLikeHybridObservation()
        val after = buildMeituanLikeHybridObservation()
        assertTrue("主体为大量无标签自绘可点卡片时必须标记为 imageOrCanvasHeavy", before.imageOrCanvasHeavy)

        val page1Bmp = renderContentPageBitmap(cardOffset = 0)
        val page2Bmp = renderContentPageBitmap(cardOffset = 1)
        val page1Sample = ScreenshotScalePolicy.computeContentSample(page1Bmp)!!
        val page2Sample = ScreenshotScalePolicy.computeContentSample(page2Bmp)!!
        page1Bmp.recycle()
        page2Bmp.recycle()
        assertTrue("不同商品页位图采样应检出实质视觉变化", VisualContentDelta.hasSubstantiveChange(page1Sample, page2Sample, "p1", "p2"))

        for (dir in listOf(SwipeDirection.UP, SwipeDirection.DOWN, SwipeDirection.LEFT, SwipeDirection.RIGHT)) {
            val swipe = AgentAction.Swipe(500, 720, 500, 360, 350).withSemantic(dir, SwipeMagnitude.SHORT, null)
            val diff = ObservationDiffer.compute(
                action = swipe,
                beforePkg = "com.sankuai.meituan",
                before = before,
                beforeDigest = "page-same-digest-check-sample",
                afterPkg = "com.sankuai.meituan",
                after = after,
                afterDigest = "page-same-digest-check-sample",
                beforeSample = page1Sample,
                afterSample = page2Sample,
            )
            assertEquals("方向 $dir 通过真实位图采样必须判定 VISUAL_CONTENT_CHANGED", StructuralChangeKind.VISUAL_CONTENT_CHANGED, diff.kind)
            assertTrue("方向 $dir 实质换屏后必须认定画面有效推进: ${diff.summaryText}", diff.effectiveChanged)
            assertFalse("方向 $dir 不得误判为疑似已到底部: ${diff.summaryText}", diff.swipeBoundarySuspected)
            val tier = StepOutcomeClassifier.classify(
                action = swipe,
                beforePkg = "com.sankuai.meituan",
                afterPkg = "com.sankuai.meituan",
                afterObs = after,
                diff = diff,
            )
            assertEquals("自绘列表滑动实质推进应判为 PROGRESSED", StepOutcomeTier.PROGRESSED, tier)
        }

        // 对称点：同页 Tap 触发自绘主区位图更新，同样判为 VISUAL_CONTENT_CHANGED + PROGRESSED
        val tapAction = AgentAction.Tap(500, 900)
        val tapVisualDiff = ObservationDiffer.compute(
            action = tapAction,
            beforePkg = "com.sankuai.meituan",
            before = before,
            beforeDigest = "tap-d1",
            afterPkg = "com.sankuai.meituan",
            after = after,
            afterDigest = "tap-d2",
            beforeSample = page1Sample,
            afterSample = page2Sample,
        )
        assertEquals(StructuralChangeKind.VISUAL_CONTENT_CHANGED, tapVisualDiff.kind)
        assertTrue(tapVisualDiff.effectiveChanged)
        assertFalse(tapVisualDiff.swipeBoundarySuspected)
        assertEquals(
            StepOutcomeTier.PROGRESSED,
            StepOutcomeClassifier.classify(tapAction, "com.sankuai.meituan", "com.sankuai.meituan", after, tapVisualDiff),
        )

        // 仅顶部状态栏 + 底部导航栏 + 右侧滚动条边缘微变 -> 内容主区采样不变，准确判定到底与 NO_CHANGE
        val jitterBmp1 = renderContentPageBitmap(cardOffset = 0, topChromeColor = Color.WHITE, bottomChromeColor = Color.WHITE)
        val jitterBmp2 = renderContentPageBitmap(cardOffset = 0, topChromeColor = Color.RED, bottomChromeColor = Color.BLUE, edgeScrollbarColor = Color.DKGRAY)
        val sample1 = ScreenshotScalePolicy.computeContentSample(jitterBmp1)!!
        val sample2 = ScreenshotScalePolicy.computeContentSample(jitterBmp2)!!
        jitterBmp1.recycle()
        jitterBmp2.recycle()
        assertEquals("顶底栏与滚动条边缘变化不应改变内容主区 8x12 采样", sample1.toList(), sample2.toList())

        val swipeBottomJitter = ObservationDiffer.compute(
            action = AgentAction.Swipe(500, 720, 500, 360, 350),
            beforePkg = "com.sankuai.meituan",
            before = before,
            beforeDigest = "bottom-1",
            afterPkg = "com.sankuai.meituan",
            after = after,
            afterDigest = "bottom-1-scrollbar-fade",
            beforeSample = sample1,
            afterSample = sample2,
        )
        assertEquals(StructuralChangeKind.NO_STRUCTURAL_CHANGE, swipeBottomJitter.kind)
        assertFalse("仅顶底栏/边缘滚动条微变不得误判为滚动推进", swipeBottomJitter.effectiveChanged)
        assertTrue("真到底且主区无变化时必须标记疑似到底", swipeBottomJitter.swipeBoundarySuspected)
        assertEquals(
            StepOutcomeTier.NO_CHANGE,
            StepOutcomeClassifier.classify(
                AgentAction.Swipe(500, 720, 500, 360, 350),
                "com.sankuai.meituan",
                "com.sankuai.meituan",
                after,
                swipeBottomJitter,
            ),
        )

        // 局部极微动画阈值边界：仅有 2 个格点微小变化（变化率 < 0.20 且平均差 < 10.0）不误判为换页推进
        val tinyBase = ByteArray(96) { 100 }
        val tinyAnim = tinyBase.copyOf().apply {
            this[10] = 120.toByte()
            this[11] = 120.toByte()
        }
        assertFalse(
            "局部微小动画不得误判为整页视觉推进",
            VisualContentDelta.hasSubstantiveChange(tinyBase, tinyAnim, "d1", "d2"),
        )
    }

    @Suppress("DEPRECATION")
    @Test
    fun `AC-002 retains scrollable container, preserves image after read_screen on visual-heavy page, and avoids locking swipe on single NO_CHANGE`() {
        val indexed = buildMeituanLikeHybridObservation()
        assertTrue("无标签可滚动容器必须保留在结构快照中", indexed.hasScrollableArea())
        assertTrue("分区文本视图应标记可滚动列表容器: ${indexed.formattedText}", indexed.formattedText.contains("[可滚]"))

        // 真实 AccessibilityUiObserver.readFullScreenText 在自绘页须附带提示且 Runtime 下一步不得丢截图
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            val root = AccessibilityNodeInfo.obtain().apply {
                packageName = "com.sankuai.meituan"
                setBoundsInScreen(Rect(0, 0, 1080, 2400))
            }
            listOf("蜜雪冰城", "团购", "姜家园", "综合排序").forEachIndexed { idx, title ->
                val lblNode = AccessibilityNodeInfo.obtain().apply {
                    packageName = "com.sankuai.meituan"
                    text = title
                    isClickable = true
                    setBoundsInScreen(Rect(40 + idx * 240, 120, 260 + idx * 240, 220))
                }
                shadowOf(root).addChild(lblNode)
            }
            val listNode = AccessibilityNodeInfo.obtain().apply {
                packageName = "com.sankuai.meituan"
                isScrollable = true
                viewIdResourceName = "com.sankuai.meituan:id/h85"
                setBoundsInScreen(Rect(0, 340, 1080, 2320))
            }
            repeat(5) { i ->
                val card = AccessibilityNodeInfo.obtain().apply {
                    packageName = "com.sankuai.meituan"
                    isClickable = true
                    setBoundsInScreen(Rect(20, 400 + i * 360, 1060, 720 + i * 360))
                }
                shadowOf(listNode).addChild(card)
            }
            shadowOf(root).addChild(listNode)
            val win = AccessibilityWindowInfo.obtain()
            shadowOf(win).apply {
                setType(AccessibilityWindowInfo.TYPE_APPLICATION)
                setActive(true)
                setBoundsInScreen(Rect(0, 0, 1080, 2400))
                setRoot(root)
            }
            shadowOf(service).setWindows(listOf(win))

            val a11yObserver = AccessibilityUiObserver(
                serviceProvider = { service },
                packageAllowed = { AgentPackages.isPackageAllowed(it, AgentScopeMode.DAILY) },
            )
            val a11yIndexed = a11yObserver.observeIndexed()!!
            assertTrue("真实无障碍树未标注可滚动容器必须保留", a11yIndexed.hasScrollableArea())
            assertEquals("真实无障碍树必须统计到 5 处无标签可点卡片而非提前丢弃", 5, a11yIndexed.unlabeledInteractiveCount)
            assertTrue("含 4 项顶栏控件与 5 张无标签可点卡时必须判定 imageOrCanvasHeavy", a11yIndexed.imageOrCanvasHeavy)
            val readText = a11yObserver.readFullScreenText()
            assertTrue("read_screen 在自绘页须明确提示未涵盖商品价格细节且标出 5 处未标注交互区域: $readText", readText.contains("自绘") && readText.contains("5 处") && readText.contains("截图"))

            // LocalAgentRuntime 在自绘页执行 read_screen 后，下一轮仍须保持 STRUCTURE_AND_IMAGE 不降级 STATUS_ONLY
            val observedTiers = mutableListOf<ObservationTier>()
            val frame = AgentFrame(1L, "QUJD", "d1", 100L)
            val readRuntime = LocalAgentRuntime(
                config = AgentRunConfig(maxSteps = 4, stuckThreshold = 3),
                frames = object : FrameSource {
                    override fun latest(): AgentFrame = frame
                    override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame = frame
                },
                observer = a11yObserver,
                decider = object : Decider {
                    override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision {
                        observedTiers += observation.tier
                        return when (step) {
                            1 -> Decision(action = AgentAction.ReadScreen, frameSeq = frame.seq)
                            else -> Decision(action = AgentAction.Finish(FinishStatus.PARTIAL, "仅看图"), reply = "仅看图", frameSeq = frame.seq)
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
                toolbox = object : HarnessToolbox {
                    override fun readScreen(): String = readText
                },
            )
            readRuntime.run("查看当前页面")
            assertEquals(listOf(ObservationTier.STRUCTURE_AND_IMAGE, ObservationTier.STRUCTURE_AND_IMAGE), observedTiers)
        } finally {
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }

        // AvoidGuard：区分方向、幅度与容器作用域；单次无变化不封死；连续 2 次无变化后拦截并产出切换指引
        val guard = AvoidGuard()
        val shortUp = AgentAction.Swipe(500, 720, 500, 360, 350).withSemantic(SwipeDirection.UP, SwipeMagnitude.SHORT, null)
        val longUp = AgentAction.Swipe(500, 810, 500, 190, 450).withSemantic(SwipeDirection.UP, SwipeMagnitude.LONG, null)
        val coordLongUp = AgentAction.Swipe(500, 820, 500, 180, 450)
        val fullScopeUp = AgentAction.Swipe(500, 720, 500, 360, 350).withSemantic(SwipeDirection.UP, SwipeMagnitude.SHORT, " full ")
        val downShort = AgentAction.Swipe(500, 360, 500, 720, 350).withSemantic(SwipeDirection.DOWN, SwipeMagnitude.SHORT, null)
        val leftShort = AgentAction.Swipe(760, 500, 240, 500, 350).withSemantic(SwipeDirection.LEFT, SwipeMagnitude.SHORT, null)
        val rightShort = AgentAction.Swipe(240, 500, 760, 500, 350).withSemantic(SwipeDirection.RIGHT, SwipeMagnitude.SHORT, null)
        val container7Raw = AgentAction.Swipe(500, 720, 500, 360, 350).withSemantic(SwipeDirection.UP, SwipeMagnitude.SHORT, "@7")
        val container7Resolved = AgentAction.Swipe(480, 760, 480, 420, 350)
        val container8Raw = AgentAction.Swipe(500, 720, 500, 360, 350).withSemantic(SwipeDirection.UP, SwipeMagnitude.SHORT, "@8")

        guard.recordStepOutcome(shortUp, shortUp, "com.sankuai.meituan", StepOutcomeTier.NO_CHANGE)
        assertNull("单次 swipe(up, short) 无变化后不应立刻封死后续同向短滑", guard.evaluateBeforeExecute(shortUp, shortUp, "com.sankuai.meituan"))
        assertNull("单次 swipe(up, short) 无变化后更不应封死换幅长滑", guard.evaluateBeforeExecute(longUp, longUp, "com.sankuai.meituan"))

        guard.recordStepOutcome(shortUp, shortUp, "com.sankuai.meituan", StepOutcomeTier.NO_CHANGE)
        val intercept = guard.evaluateBeforeExecute(shortUp, shortUp, "com.sankuai.meituan")!!
        assertTrue(
            "硬拦截 switchGuidance 应明确提示切换幅度、容器或方向：${intercept.switchGuidance}",
            intercept.switchGuidance.contains("滑动幅度") && intercept.switchGuidance.contains("@编号"),
        )
        assertTrue(
            "activeAvoidPrompts 应向后续决策注入滑动黑名单提示：${guard.activeAvoidPrompts("com.sankuai.meituan")}",
            guard.activeAvoidPrompts("com.sankuai.meituan").any { it.contains("swipe(up,short)") },
        )
        assertNotNull("\"full\"/\"content\" 归一化后应与全屏短滑同桶拦截", guard.evaluateBeforeExecute(fullScopeUp, fullScopeUp, "com.sankuai.meituan"))
        assertNull("short 拦截后仍允许切换为 semantic long 幅度尝试", guard.evaluateBeforeExecute(longUp, longUp, "com.sankuai.meituan"))
        assertNull("short 拦截后纯坐标长滑（跨度>=500）同样归入 long 桶不被误拦", guard.evaluateBeforeExecute(coordLongUp, coordLongUp, "com.sankuai.meituan"))
        assertNull("up 拦截不得误封 DOWN 方向", guard.evaluateBeforeExecute(downShort, downShort, "com.sankuai.meituan"))
        assertNull("up 拦截不得误封 LEFT 方向", guard.evaluateBeforeExecute(leftShort, leftShort, "com.sankuai.meituan"))
        assertNull("up 拦截不得误封 RIGHT 方向", guard.evaluateBeforeExecute(rightShort, rightShort, "com.sankuai.meituan"))
        assertNull("全局滑动拦截后指定容器 @7 的滑动仍允许尝试", guard.evaluateBeforeExecute(container7Raw, container7Resolved, "com.sankuai.meituan"))

        guard.recordStepOutcome(container7Raw, container7Resolved, "com.sankuai.meituan", StepOutcomeTier.NO_CHANGE)
        guard.recordStepOutcome(container7Raw, container7Resolved, "com.sankuai.meituan", StepOutcomeTier.NO_CHANGE)
        val container7Intercept = guard.evaluateBeforeExecute(container7Raw, container7Resolved, "com.sankuai.meituan")!!
        assertTrue("带 @7 容器目标解析为纯坐标后仍按 @7 作用域拦截: ${container7Intercept.displayRule}", container7Intercept.displayRule.contains("@7"))
        assertNull("@7 拦截不得误封其他容器 @8", guard.evaluateBeforeExecute(container8Raw, container8Raw, "com.sankuai.meituan"))
    }

    @Test
    fun `AC-003 prompt guides extremum browsing and FinishConsistencyVerifier enforces list coverage without false positives`() {
        val promptWithFinish = PromptAssembler.assembleSystemPrompt(
            scopeMode = AgentScopeMode.DAILY,
            enabledTools = setOf(HarnessTool.TAP_ELEMENT, HarnessTool.FINISH),
        )
        assertTrue(
            "启用 FINISH 时系统提示词应约束极值/最便宜检索优先排序或确认翻页到底:\n$promptWithFinish",
            promptWithFinish.contains("最便宜") && promptWithFinish.contains("排序") && promptWithFinish.contains("真实底部") && promptWithFinish.contains("finish(success)"),
        )
        val promptWithoutFinish = PromptAssembler.assembleSystemPrompt(
            scopeMode = AgentScopeMode.DAILY,
            enabledTools = setOf(HarnessTool.TAP_ELEMENT, HarnessTool.SWIPE),
        )
        assertFalse(
            "禁用 FINISH 工具时不得泄露 finish(success) 极值结案指令:\n$promptWithoutFinish",
            promptWithoutFinish.contains("finish(success)"),
        )
        assertFalse("禁用 FINISH 工具时不应输出最便宜极值结案规范:\n$promptWithoutFinish", promptWithoutFinish.contains("最便宜"))

        val obs = buildMeituanLikeHybridObservation()
        val elements = obs.elements.map { it.label }
        val swipeAction = AgentAction.Swipe(500, 720, 500, 360, 350)
        fun verifyFinish(
            goal: String = "找蜜雪冰城最便宜的商品",
            reply: String = "结果",
            executedScreenActions: Int = 1,
            lastStepOutcome: StepOutcomeTier? = StepOutcomeTier.PROGRESSED,
            lastStepSwipeBoundary: Boolean = false,
            lastStepDigestChanged: Boolean = false,
            executedSwipes: Int = 0,
            hasSortedOrFiltered: Boolean = false,
            lastExecutedAction: AgentAction? = null,
            lastStepVisualProgressed: Boolean = false,
        ) = FinishConsistencyVerifier.verify(
            goal = goal,
            finishAction = AgentAction.Finish(FinishStatus.SUCCESS, reply),
            executedScreenActions = executedScreenActions,
            hasUnverifiedTextInput = false,
            hasUnsubmittedTypedDraft = false,
            lastStepOutcome = lastStepOutcome,
            lastStepWasBlocked = false,
            wasDuplicateSendGuard = false,
            lastStepSwipeBoundary = lastStepSwipeBoundary,
            lastStepDigestChanged = lastStepDigestChanged,
            currentIndexed = obs,
            currentElements = elements,
            executedSwipes = executedSwipes,
            hasSortedOrFiltered = hasSortedOrFiltered,
            lastExecutedAction = lastExecutedAction,
            lastStepVisualProgressed = lastStepVisualProgressed,
        )

        // 1) 极值任务未滑过且未排序直接抢答 finish(success) -> 拦截
        assertTrue(
            "未对可滚动自绘商品列表执行任何滑动或排序时直接 finish(success) 应被拦截",
            verifyFinish(lastStepDigestChanged = true) is FinishVerification.RejectPremature,
        )
        // 2) 刚刚滑动并滑出新内容（尚未到达底部）就急着结束 -> 拦截
        assertTrue(
            "上一次滑动刚滑出新内容且未确认到底时不得过早结束",
            verifyFinish(executedScreenActions = 2, lastStepDigestChanged = true, executedSwipes = 1, lastExecutedAction = swipeAction, lastStepVisualProgressed = true) is FinishVerification.RejectPremature,
        )
        // 2b) 非只读目标在混合自绘页 (elements.size > 2) 上 NO_CHANGE 场景仅在视觉内容确认推进时放行
        assertEquals(
            "混合自绘页即使 elements.size>2，当视觉内容确实推进时也应允许放行",
            FinishVerification.Allow,
            verifyFinish(goal = "打开冰鲜柠檬水详情页", lastStepOutcome = StepOutcomeTier.NO_CHANGE, lastStepVisualProgressed = true),
        )
        assertTrue(
            "混合自绘页仅边缘/顶栏微变 (lastStepVisualProgressed=false) 而主区未推进时不得被 digestChanged 误放行",
            verifyFinish(goal = "打开冰鲜柠檬水详情页", lastStepOutcome = StepOutcomeTier.NO_CHANGE, lastStepDigestChanged = true, lastStepVisualProgressed = false) is FinishVerification.RejectPremature,
        )
        // 3) 真实到达底部（lastStepSwipeBoundary=true）或零操作纯问答 -> 放行
        assertEquals(
            FinishVerification.Allow,
            verifyFinish(executedScreenActions = 4, lastStepOutcome = StepOutcomeTier.NO_CHANGE, lastStepSwipeBoundary = true, executedSwipes = 3, lastExecutedAction = swipeAction),
        )
        assertEquals(
            FinishVerification.Allow,
            verifyFinish(goal = "刚才蜜雪冰城哪款最便宜", executedScreenActions = 0, lastStepOutcome = null),
        )

        // 5) 真实 LocalAgentRuntime 路径验证：a) 点击价格排序按钮自动识别 hasSortedOrFiltered 并放行 finish(success)；
        //    b) 滑动有推进后插入 Wait 仍保持未到底拦截直至再次滑到底部
        runRuntimeExtremumSortAndWaitChecks(obs)
    }

    private fun runHybridRuntimeScenario(
        goal: String,
        obs: IndexedObservation,
        maxSteps: Int,
        sampleProvider: () -> ByteArray,
        onExecute: (AgentAction) -> Unit,
        decideAction: (frame: AgentFrame, observation: ObservationView, step: Int) -> Decision,
    ): RunResult {
        var seq = 0L
        return LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = maxSteps, stuckThreshold = 3),
            frames = object : FrameSource {
                override fun latest(): AgentFrame {
                    seq++
                    return AgentFrame(seq, "QUJD", "d-$seq", seq * 200L, contentSample = sampleProvider())
                }
                override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame = latest()
            },
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(foregroundPackage = "com.sankuai.meituan", allowedPackage = true)
                override fun elements(): List<String> = obs.elements.map { it.label }
                override fun observeIndexed(): IndexedObservation = obs
            },
            decider = object : Decider {
                override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision =
                    decideAction(frame, observation, step)
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction): ExecutionResult {
                    onExecute(action)
                    return ExecutionResult(true)
                }
                override fun releaseAll() = Unit
            },
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
            toolbox = object : HarnessToolbox {
                override fun resolveTarget(target: String): TargetResolution = ElementTargetResolver.resolve(target, obs.elements)
            },
        ).run(goal)
    }

    private fun runRuntimeExtremumSortAndWaitChecks(baseObs: IndexedObservation) {
        val sortObs = buildMeituanLikeHybridObservation(
            extraTopFilterNode = ObservedNode("价格从低到高", Rect(280, 360, 520, 420), clickable = true, editable = false, password = false, viewId = "com.sankuai.meituan:id/sort_price"),
        )
        val sortBeforeBmp = renderContentPageBitmap(0)
        val sortAfterBmp = renderContentPageBitmap(1)
        val sortBeforeSample = ScreenshotScalePolicy.computeContentSample(sortBeforeBmp)!!
        val sortAfterSample = ScreenshotScalePolicy.computeContentSample(sortAfterBmp)!!
        sortBeforeBmp.recycle()
        sortAfterBmp.recycle()

        var sortedPhase = false
        val sortRes = runHybridRuntimeScenario(
            goal = "找蜜雪冰城最便宜的商品",
            obs = sortObs,
            maxSteps = 5,
            sampleProvider = { if (sortedPhase) sortAfterSample else sortBeforeSample },
            onExecute = { if (it is AgentAction.Tap) sortedPhase = true },
            decideAction = { frame, _, step ->
                if (step == 1) {
                    Decision(action = AgentAction.TapElement("价格从低到高"), thought = "按价格升序", frameSeq = frame.seq)
                } else {
                    Decision(action = AgentAction.Finish(FinishStatus.SUCCESS, "排序后首项最低 2 元"), reply = "排序后首项最低 2 元", frameSeq = frame.seq)
                }
            },
        )
        assertEquals("通过真实 TapElement 点击排序后应由运行时识别并放行 finish(success)", LocalAgentRuntime.STATUS_FINISHED, sortRes.status)
        assertEquals(1, sortRes.stepsExecuted)

        // b) 滑动有推进 -> 插入 Wait -> 尝试 finish(success) 仍应被拦截，直到后续滑至真实底部才可完成
        var waitCaseIdx = 0
        var waitRejectedCount = 0
        val waitSamples = listOf(sortBeforeSample, sortAfterSample, sortAfterSample)
        val waitRes = runHybridRuntimeScenario(
            goal = "找蜜雪冰城最便宜的商品",
            obs = baseObs,
            maxSteps = 8,
            sampleProvider = { waitSamples[waitCaseIdx.coerceAtMost(waitSamples.lastIndex)] },
            onExecute = { if (it is AgentAction.Swipe) waitCaseIdx++ },
            decideAction = { frame, observation, step ->
                if (observation.lastActionSummary?.contains("终态复核未通过") == true) waitRejectedCount++
                val reachedBottom = observation.lastReceiptSummary?.contains("到底") == true
                when {
                    step == 1 -> Decision(action = AgentAction.Swipe(500, 720, 500, 360, 350), frameSeq = frame.seq)
                    step == 2 -> Decision(action = AgentAction.Wait(400), frameSeq = frame.seq)
                    step == 3 -> Decision(action = AgentAction.Finish(FinishStatus.SUCCESS, "过早总结"), reply = "过早总结", frameSeq = frame.seq)
                    !reachedBottom -> Decision(action = AgentAction.Swipe(500, 720, 500, 360, 350), frameSeq = frame.seq)
                    else -> Decision(action = AgentAction.Finish(FinishStatus.SUCCESS, "到底确认最低价"), reply = "到底确认最低价", frameSeq = frame.seq)
                }
            },
        )
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, waitRes.status)
        assertTrue("滑动推进后插入 Wait 不得绕过未触底拦截", waitRejectedCount >= 1)
    }

    @Test
    fun `AC-004 runtime scrolls through multi-page self-drawn list until true bottom before finishing`() {
        val pageObs = buildMeituanLikeHybridObservation()
        var swipesExecuted = 0
        var prematureRejectedCount = 0
        val stepSummaries = mutableListOf<String>()
        val renderedSamples = (0..3).map { offset ->
            val bmp = renderContentPageBitmap(offset)
            val s = ScreenshotScalePolicy.computeContentSample(bmp)!!
            bmp.recycle()
            s
        }
        val pageSamples = listOf(renderedSamples[0], renderedSamples[1], renderedSamples[2], renderedSamples[3], renderedSamples[3])
        var currentPageIdx = 0

        val result = runHybridRuntimeScenario(
            goal = "找蜜雪冰城最便宜的商品",
            obs = pageObs,
            maxSteps = 12,
            sampleProvider = { pageSamples[currentPageIdx.coerceAtMost(pageSamples.lastIndex)] },
            onExecute = {
                if (it is AgentAction.Swipe) {
                    swipesExecuted++
                    currentPageIdx = (currentPageIdx + 1).coerceAtMost(pageSamples.lastIndex)
                }
            },
            decideAction = { frame, observation, step ->
                observation.lastReceiptSummary?.let { stepSummaries += it }
                if (observation.lastActionSummary?.contains("终态复核未通过") == true) {
                    prematureRejectedCount++
                }
                val reachedBottom = observation.lastReceiptSummary?.contains("到底") == true
                when {
                    step == 1 -> Decision(action = AgentAction.TapElement("团购"), thought = "切换到团购页", frameSeq = frame.seq)
                    step == 2 -> Decision(action = AgentAction.Finish(FinishStatus.SUCCESS, "首屏最低 5.5 元"), reply = "首屏最低 5.5 元", frameSeq = frame.seq)
                    !reachedBottom -> Decision(
                        action = AgentAction.Swipe(500, 720, 500, 360, 350).withSemantic(SwipeDirection.UP, SwipeMagnitude.SHORT, null),
                        thought = "继续下滑浏览下一页",
                        frameSeq = frame.seq,
                        notes = listOf("第${step}步候选商品"),
                    )
                    else -> Decision(action = AgentAction.Finish(FinishStatus.SUCCESS, "全部翻完，最便宜为甜蜜蜜 2 元"), reply = "全部翻完，最便宜为甜蜜蜜 2 元", frameSeq = frame.seq)
                }
            },
        )
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, result.status)
        assertTrue("首屏抢答必须被终态复核拦截至少 1 次", prematureRejectedCount >= 1)
        assertTrue("应允许连续下翻多页直到真正触底（期望 >= 4 次滑动），实际=$swipesExecuted", swipesExecuted >= 4)
        assertTrue("多步滚动应产出视觉内容更新回执: $stepSummaries", stepSummaries.any { it.contains("视觉内容已更新") })
        assertTrue("真到底一步应产出疑似到底回执: $stepSummaries", stepSummaries.any { it.contains("到底") })
        assertTrue("任务小账本应保留逐屏采集的候选笔记: ${result.notes}", result.notes.any { it.contains("候选商品") })
        assertEquals("全部翻完，最便宜为甜蜜蜜 2 元", result.reply)
    }
}
