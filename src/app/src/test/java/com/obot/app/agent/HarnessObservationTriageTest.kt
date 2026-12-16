package com.obot.app.agent

import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo
import com.obot.app.service.CaptureShotResult
import com.obot.app.service.ObservedNode
import com.obot.app.service.ObservedWindow
import com.obot.app.service.ObservationIndexer
import com.obot.app.service.OnDemandFrameSource
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], qualifiers = "w1080dp-h2400dp-mdpi")
class HarnessObservationTriageTest {

    private fun testConfig(scopeMode: AgentScopeMode = AgentScopeMode.DAILY) = testAgentConfig(
        vlmBaseUrl = "https://api.example.com",
        vlmApiKey = "test-key",
        vlmModel = "vlm-test",
        scopeMode = scopeMode,
    )

    @Test
    fun `AC-001 steady multi-step runtime reuses readback frame with 1 capture per action and invalidates on foreground switch`() {
        val clock = AtomicLong(1_000L)
        val stop = HardStopController { clock.get() }
        var shotCount = 0
        val source = OnDemandFrameSource(
            captureOneShot = {
                shotCount++
                CaptureShotResult.Success(
                    jpegBase64 = "frame-$shotCount",
                    digest = "digest-$shotCount",
                    capturedAtMs = clock.get(),
                )
            },
            canCapture = { true },
            stop = stop,
            clockMs = { clock.get() },
            sleeper = { clock.addAndGet(it) },
            minIntervalMs = 360L,
        )

        var currentPkg = "com.sankuai.meituan"
        var currentSig = "com.sankuai.meituan|page-1"
        val observer = object : UiObserver {
            override fun snapshot(): UiSnapshot = UiSnapshot(
                foregroundPackage = currentPkg,
                allowedPackage = true,
            )

            override fun elements(): List<String> = listOf("按钮A", "按钮B", "按钮C", "按钮D")

            override fun contentSignature(): String = currentSig
        }

        val seenFrameSeqs = mutableListOf<Long>()
        val script = ArrayDeque(
            listOf(
                AgentAction.Tap(200, 300),
                AgentAction.Tap(400, 500),
                AgentAction.Tap(600, 700),
                AgentAction.Finish,
            )
        )

        val actuator = object : Actuator {
            var execCount = 0
            override fun execute(action: AgentAction): ExecutionResult {
                execCount++
                currentSig = "$currentPkg|after-$execCount"
                return ExecutionResult(true)
            }

            override fun releaseAll() = Unit
        }

        // 1) 稳态 3 步动作 + Finish：总截图次数应严格为 N + 1 = 4 次（首帧 1 次 + 每步回读 1 次），而非旧版 2*N + 1 = 7 次
        val steadyRuntime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 6, stuckThreshold = 3, frameTimeoutMs = 1_000L),
            frames = source,
            observer = observer,
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ): Decision {
                    seenFrameSeqs += frame.seq
                    val nextAction = script.removeFirst()
                    return Decision(action = nextAction, reply = "完成三步", frameSeq = frame.seq)
                }
            },
            actuator = actuator,
            feedback = object : AgentFeedback {
                override fun notify(message: String) = Unit
            },
            stop = stop,
        )

        val steadyResult = steadyRuntime.run("连续点按三次后结束")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, steadyResult.status)
        assertEquals("稳态 3 次动作 + 结束仅触发 4 次按需截图（1 初始 + 3 回读复用）", 4L, source.captureCount)
        assertEquals("每步决策直接复用前一步回读的新帧序号", listOf(1L, 2L, 3L, 4L), seenFrameSeqs)

        // 2) 两步之间前台包名发生外部切换时，必须作废缓存回读帧并实时重取新帧
        val switchSeenSeqs = mutableListOf<Long>()
        val switchSeenPkgs = mutableListOf<String>()
        var rawCaptures = 0
        currentPkg = "com.sankuai.meituan"
        currentSig = "com.sankuai.meituan|home"
        var readbackDone = false
        val preciseObserver = object : UiObserver {
            var postReadbackSnapRead = false
            override fun snapshot(): UiSnapshot {
                if (readbackDone && postReadbackSnapRead) {
                    currentPkg = "com.dianping.v1"
                    currentSig = "com.dianping.v1|detail"
                }
                if (readbackDone) postReadbackSnapRead = true
                return UiSnapshot(foregroundPackage = currentPkg, allowedPackage = true)
            }

            override fun elements(): List<String> = listOf("详情", "收藏", "分享", "购买")
            override fun contentSignature(): String = currentSig
        }
        val preciseFrames = object : FrameSource {
            override fun latest(): AgentFrame {
                rawCaptures++
                return AgentFrame(rawCaptures.toLong(), "b64-$rawCaptures", "dig-$rawCaptures", rawCaptures * 100L)
            }

            override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame {
                val f = latest()
                readbackDone = true
                return f
            }
        }
        val jumpResult = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 5, stuckThreshold = 3, frameTimeoutMs = 1_000L),
            frames = preciseFrames,
            observer = preciseObserver,
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ): Decision {
                    switchSeenSeqs += frame.seq
                    switchSeenPkgs += observation.foregroundPackage
                    return if (step == 1) {
                        Decision(action = AgentAction.Tap(300, 400), frameSeq = frame.seq)
                    } else {
                        Decision(action = AgentAction.Finish, reply = "已重取新包画面", frameSeq = frame.seq)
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
            stop = stop,
        ).run("点击跳转外部应用")

        assertEquals(LocalAgentRuntime.STATUS_FINISHED, jumpResult.status)
        assertEquals(listOf("com.sankuai.meituan", "com.dianping.v1"), switchSeenPkgs)
        assertEquals("两步间前台从美团切到大众点评后，缓存帧 seq=2 必须作废并重取 seq=3", listOf(1L, 3L), switchSeenSeqs)
        assertEquals(3, rawCaptures)
    }

    @Test
    fun `AC-002 multi-window indexer aggregates popups, skips IME and system bars, masks passwords, partitions zones, truncates with notice, and resolves refs and fuzzy hints`() {
        val mainNodes = listOf(
            ObservedNode("返回", Rect(20, 80, 120, 180), clickable = true, editable = false, password = false),
            ObservedNode(
                label = "搜索奶茶",
                bounds = Rect(150, 80, 920, 180),
                clickable = true,
                editable = true,
                password = false,
                focused = true,
            ),
            ObservedNode("加入购物车", Rect(720, 600, 1000, 720), clickable = true, editable = false, password = false),
            ObservedNode("加入购物车", Rect(720, 1200, 1000, 1320), clickable = true, editable = false, password = false),
            ObservedNode(
                label = "MySuperSecret999",
                actualText = "MySuperSecret999",
                bounds = Rect(100, 1450, 980, 1560),
                clickable = true,
                editable = true,
                password = true,
            ),
            ObservedNode(
                label = "立即购买(¥99)",
                bounds = Rect(640, 2180, 1020, 2320),
                clickable = true,
                editable = false,
                password = false,
                selected = true,
            ),
        )
        val popupNodes = listOf(
            ObservedNode("规格选择抽屉", Rect(80, 1500, 1000, 1580), clickable = false, editable = false, password = false),
            ObservedNode("确认规格", Rect(560, 1700, 980, 1820), clickable = true, editable = false, password = false),
        )
        val imeNodes = listOf(
            ObservedNode("搜狗输入法候选词", Rect(0, 1600, 1080, 2400), clickable = true, editable = false, password = false),
            ObservedNode("发送键IME", Rect(900, 2200, 1080, 2380), clickable = true, editable = false, password = false),
        )
        val sysNodes = listOf(
            ObservedNode("5G 100% 12:30", Rect(0, 0, 1080, 60), clickable = false, editable = false, password = false),
            ObservedNode("系统导航三角", Rect(100, 2320, 300, 2400), clickable = true, editable = false, password = false),
        )

        val windows = listOf(
            ObservedWindow(AccessibilityWindowInfo.TYPE_SYSTEM, isActive = false, packageName = "com.android.systemui", nodes = sysNodes),
            ObservedWindow(AccessibilityWindowInfo.TYPE_APPLICATION, isActive = true, packageName = "com.sankuai.meituan", nodes = mainNodes),
            ObservedWindow(AccessibilityWindowInfo.TYPE_APPLICATION, isActive = false, packageName = "com.sankuai.meituan", nodes = popupNodes),
            ObservedWindow(AccessibilityWindowInfo.TYPE_INPUT_METHOD, isActive = false, packageName = "com.sohu.inputmethod.sogou", nodes = imeNodes),
        )

        val indexed = ObservationIndexer.buildIndexedObservation(
            windows = windows,
            screenWidth = 1080,
            screenHeight = 2400,
        )

        assertTrue("应识别输入法窗口处于可见态", indexed.imeVisible)
        assertTrue("应识别存在非活跃顶层弹窗/抽屉", indexed.overlayWindowPresent)
        val view = indexed.formattedText
        // 聚合主窗口与非活跃抽屉
        assertTrue(view, view.contains("搜索奶茶"))
        assertTrue(view, view.contains("规格选择抽屉"))
        assertTrue(view, view.contains("确认规格"))
        // 严格跳过输入法与系统栏节点
        assertFalse(view, view.contains("搜狗输入法"))
        assertFalse(view, view.contains("发送键IME"))
        assertFalse(view, view.contains("5G 100%"))
        assertFalse(view, view.contains("系统导航三角"))
        // 密码框绝不输出明文
        assertFalse(view, view.contains("MySuperSecret999"))
        assertTrue(view, indexed.elements.none { it.label.contains("MySuperSecret999") })
        assertTrue(view, view.contains("密码框:***"))
        // 垂直分区段标题与非默认状态展示
        assertTrue(view, view.contains("[顶栏]") && view.contains("[内容区]") && view.contains("[底栏]"))
        assertTrue("非默认聚焦与选中态应输出: $view", view.contains("已聚焦") && view.contains("已选中"))

        // 同名按钮按各自 @编号 精准消歧到不同归一化中心坐标
        val addCartButtons = indexed.elements.filter { it.label == "加入购物车" }
        assertEquals(2, addCartButtons.size)
        val firstRef = addCartButtons[0].ref
        val secondRef = addCartButtons[1].ref
        assertFalse(firstRef == secondRef)

        val res1 = ElementTargetResolver.resolve(firstRef, indexed.elements) as TargetResolution.Matched
        val res2 = ElementTargetResolver.resolve(secondRef, indexed.elements) as TargetResolution.Matched
        assertEquals(796 to 275, res1.centerX to res1.centerY)
        assertEquals(796 to 525, res2.centerX to res2.centerY)

        // 大小写、空白与全角半角折叠匹配
        val foldedMatch = ElementTargetResolver.resolve("立 即 购 买（￥９９）", indexed.elements)
        assertTrue("全角与空格差异应折叠命中: $foldedMatch", foldedMatch is TargetResolution.Matched)
        assertEquals("立即购买(¥99)", (foldedMatch as TargetResolution.Matched).element.label)

        // 模糊未精确命中时返回经大小写/空白/全角折叠后的相近候选提示（含 @编号）
        val fuzzyMiss = ElementTargetResolver.resolve("立 即 购 买 优 惠", indexed.elements)
        assertTrue("未精确命中应返回相近候选提示: $fuzzyMiss", fuzzyMiss is TargetResolution.NotFound)
        val notFound = fuzzyMiss as TargetResolution.NotFound
        assertTrue(notFound.candidates.any { it.label == "立即购买(¥99)" })
        assertTrue(notFound.diagnosticHint, notFound.diagnosticHint.contains("立即购买(¥99)") && notFound.diagnosticHint.contains("@"))

        // 超出节点或字节预算截断时显式追加部分视图与已省略数量声明，但程序侧完整快照不丢失
        val truncated = ObservationIndexer.buildIndexedObservation(
            windows = windows,
            screenWidth = 1080,
            screenHeight = 2400,
            maxNodes = 4,
            maxBytes = 2400,
        )
        assertEquals("程序侧完整结构快照仍保留全部 8 项", 8, truncated.elements.size)
        assertEquals(4, truncated.shownCount)
        assertEquals(4, truncated.omittedCount)
        assertTrue(
            "超出预算截断必须包含已省略数量与部分视图声明: ${truncated.formattedText}",
            truncated.formattedText.contains("已省略 4 项") && truncated.formattedText.contains("部分视图"),
        )
    }

    @Test
    fun `AC-003 three-tier triage switches image payload on demand, omits full app dump in daily context, and prunes disabled tools from system prompt`() {
        val cfg = testConfig(AgentScopeMode.DAILY)
        val dummyFrame = AgentFrameView("QUJD", 1080, 2400)

        // 1) 纯查询工具回合 -> STATUS_ONLY（免附截图，不含 image_url，不冗余刷整棵控件树）
        val statusTier = ObservationTriage.selectTier(
            justRanPureQueryTool = true,
            explicitImageRequested = false,
            screenChangedSinceLastAction = null,
            elementCount = 12,
            labeledElementCount = 12,
            imageOrCanvasHeavy = false,
            enteredNewPackage = false,
            selfAppForeground = false,
        )
        assertEquals(ObservationTier.STATUS_ONLY, statusTier)
        val statusPayload = JSONObject(
            VlmRequestBuilder.build(
                config = cfg,
                goal = "查找美团",
                frame = dummyFrame,
                observation = ObservationView(
                    foregroundPackage = "com.sankuai.meituan",
                    elements = listOf("@1 可点:外卖(200,300)"),
                    indexedViewText = "[内容区]\n@1 可点:外卖(200,300)",
                    toolOutput = "- 美团：com.sankuai.meituan",
                    tier = statusTier,
                ),
                memory = emptyList(),
                step = 2,
                frameSeq = 2L,
            )
        )
        val statusUserContent = statusPayload.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        assertEquals("STATUS_ONLY 不得附带 image_url", 1, statusUserContent.length())
        assertFalse(statusUserContent.toString().contains("image_url"))

        // 2) 文本控件充分的常规步 -> STRUCTURE_ONLY（包含分区 @编号 文本视图，免附截图）
        val structureTier = ObservationTriage.selectTier(
            justRanPureQueryTool = false,
            explicitImageRequested = false,
            screenChangedSinceLastAction = true,
            elementCount = 8,
            labeledElementCount = 8,
            imageOrCanvasHeavy = false,
            enteredNewPackage = false,
            selfAppForeground = false,
        )
        assertEquals(ObservationTier.STRUCTURE_ONLY, structureTier)
        val structurePayload = JSONObject(
            VlmRequestBuilder.build(
                config = cfg,
                goal = "进入外卖订单",
                frame = dummyFrame,
                observation = ObservationView(
                    foregroundPackage = "com.sankuai.meituan",
                    indexedViewText = "[内容区]\n@1 可点:我的订单(500,400)",
                    tier = structureTier,
                ),
                memory = emptyList(),
                step = 3,
                frameSeq = 3L,
            )
        )
        val structureContent = structurePayload.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        assertEquals("STRUCTURE_ONLY 不得附带 image_url", 1, structureContent.length())
        assertTrue(structureContent.getJSONObject(0).getString("text").contains("@1 可点:我的订单"))

        // 3) 空控件树、前序无变化或显式请求看图 -> 自动升级 STRUCTURE_AND_IMAGE 并附带截图
        assertEquals(
            ObservationTier.STRUCTURE_AND_IMAGE,
            ObservationTriage.selectTier(
                justRanPureQueryTool = false,
                explicitImageRequested = false,
                screenChangedSinceLastAction = true,
                elementCount = 0,
                labeledElementCount = 0,
                imageOrCanvasHeavy = true,
                enteredNewPackage = false,
                selfAppForeground = false,
            ),
        )
        assertEquals(
            ObservationTier.STRUCTURE_AND_IMAGE,
            ObservationTriage.selectTier(
                justRanPureQueryTool = false,
                explicitImageRequested = false,
                screenChangedSinceLastAction = false,
                elementCount = 10,
                labeledElementCount = 10,
                imageOrCanvasHeavy = false,
                enteredNewPackage = false,
                selfAppForeground = false,
            ),
        )
        assertEquals(
            ObservationTier.STRUCTURE_AND_IMAGE,
            ObservationTriage.selectTier(
                justRanPureQueryTool = true,
                explicitImageRequested = true,
                screenChangedSinceLastAction = true,
                elementCount = 10,
                labeledElementCount = 10,
                imageOrCanvasHeavy = false,
                enteredNewPackage = false,
                selfAppForeground = false,
            ),
        )
        val imagePayload = JSONObject(
            VlmRequestBuilder.build(
                config = cfg,
                goal = "查看画布验证码",
                frame = dummyFrame,
                observation = ObservationView(
                    foregroundPackage = "com.sankuai.meituan",
                    tier = ObservationTier.STRUCTURE_AND_IMAGE,
                ),
                memory = emptyList(),
                step = 4,
                frameSeq = 4L,
            )
        )
        val imageContent = imagePayload.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        assertEquals(2, imageContent.length())
        assertEquals("data:image/jpeg;base64,QUJD", imageContent.getJSONObject(1).getJSONObject("image_url").getString("url"))

        // 4) 日常模式不再每步全量注入本机已安装应用清单
        val store = LocalAgentStore(
            org.robolectric.RuntimeEnvironment.getApplication(),
            InMemorySecretStore(),
        )
        store.append(
            TaskRecord(
                id = "r1",
                goal = "查天气",
                status = LocalAgentRuntime.STATUS_FINISHED,
                reply = "晴天 22 度",
                steps = 1,
                createdAtMs = System.currentTimeMillis(),
            )
        )
        val dailyExtra = StandaloneAgentHost.buildExtraContext(store, AgentScopeMode.DAILY)
        assertTrue("保留近期简短对话记录", dailyExtra.any { it.contains("近期对话") })
        assertTrue("严禁在日常模式每步注入本机已安装应用全量清单: $dailyExtra", dailyExtra.none { it.contains("本机已安装应用") })

        // 5) 系统提示词按实际启用工具集合动态裁剪：禁用工具绝不出现在枚举与说明段中
        val subsetTools = setOf(
            HarnessTool.TAP_ELEMENT,
            HarnessTool.SWIPE,
            HarnessTool.BACK,
            HarnessTool.FINISH,
        )
        val prunedPrompt = VlmRequestBuilder.systemPrompt(AgentScopeMode.DAILY, enabledTools = subsetTools)
        assertTrue(prunedPrompt, prunedPrompt.contains("tap_element"))
        assertTrue(prunedPrompt, prunedPrompt.contains("swipe"))
        assertTrue(prunedPrompt, prunedPrompt.contains("back"))
        assertTrue(prunedPrompt, prunedPrompt.contains("finish"))
        for (disabled in listOf("list_apps", "read_screen", "remember", "long_press", "launch", "key", "request_image")) {
            assertFalse("禁用工具 $disabled 不得残留在系统提示词中:\n$prunedPrompt", prunedPrompt.contains(disabled))
        }
        assertFalse(
            "禁用 type 工具时不得出现输入指令 \"type\" 枚举或说明:\n$prunedPrompt",
            Regex("""\btype\b""").containsMatchIn(prunedPrompt.replace("\"type\":", "\"kind\":")),
        )
    }
}
