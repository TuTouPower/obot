package com.obot.app.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class VlmProtocolTest {
    private fun response(content: Any): String = JSONObject().put(
        "choices", JSONArray().put(
            JSONObject().put("message", JSONObject().put("role", "assistant").put("content", content))
        )
    ).toString()

    private fun config() = testAgentConfig(
        vlmBaseUrl = "https://api.example.com",
        vlmApiKey = "key",
        vlmModel = "vlm-1",
    )

    @Test
    fun `request carries model, prompt, goal and jpeg data uri`() {
        val json = JSONObject(
            VlmRequestBuilder.build(
                config(), "打开表单", AgentFrameView("QUJD", 1080, 2400),
                ObservationView("com.obot.testapp", elements = listOf("按钮")),
                listOf("偏好=中文"), 2, 42L,
            )
        )
        assertEquals("vlm-1", json.getString("model"))
        val messages = json.getJSONArray("messages")
        assertTrue(messages.getJSONObject(0).getString("content").contains("0..1000"))
        val user = messages.getJSONObject(1).getJSONArray("content")
        assertTrue(user.getJSONObject(0).getString("text").contains("帧序号：42"))
        assertTrue(user.getJSONObject(0).getString("text").contains("偏好=中文"))
        assertEquals("data:image/jpeg;base64,QUJD", user.getJSONObject(1).getJSONObject("image_url").getString("url"))
    }

    @Test
    fun `system prompt switches allowed scope between daily and dev-test modes`() {
        val dailyJson = JSONObject(
            VlmRequestBuilder.build(
                config().copy(scopeMode = AgentScopeMode.DAILY),
                "打开微信",
                AgentFrameView("QUJD", 1080, 2400),
                ObservationView("com.tencent.mm"),
                emptyList(),
                1,
                1L,
            )
        )
        val dailyPrompt = dailyJson.getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue(dailyPrompt, dailyPrompt.contains("日常使用模式"))
        assertTrue(dailyPrompt, !dailyPrompt.contains("只允许操作测试 App com.obot.testapp"))

        val devJson = JSONObject(
            VlmRequestBuilder.build(
                config().copy(scopeMode = AgentScopeMode.DEV_TEST),
                "打开测试App",
                AgentFrameView("QUJD", 1080, 2400),
                ObservationView("com.obot.testapp"),
                emptyList(),
                1,
                1L,
            )
        )
        val devPrompt = devJson.getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue(devPrompt, devPrompt.contains("开发测试模式"))
        assertTrue(devPrompt, devPrompt.contains("只允许操作测试 App com.obot.testapp"))
    }

    @Test
    fun `daily system prompt injects superapp guardrails and context formats feedback flags`() {
        val dailyPrompt = VlmRequestBuilder.systemPrompt(AgentScopeMode.DAILY)
        assertTrue(dailyPrompt, dailyPrompt.contains("×") && dailyPrompt.contains("跳过") && dailyPrompt.contains("弹窗卡片主体"))
        assertTrue(dailyPrompt, dailyPrompt.contains("中部") && dailyPrompt.contains("店铺") && dailyPrompt.contains("头像"))
        assertTrue(dailyPrompt, dailyPrompt.contains("权限") && dailyPrompt.contains("不允许") && dailyPrompt.contains("暂不"))
        assertTrue(dailyPrompt, dailyPrompt.contains("短距离") && dailyPrompt.contains("半屏") && dailyPrompt.contains("长距离") && dailyPrompt.contains("短视频"))
        assertTrue(dailyPrompt, dailyPrompt.contains("来电"))
        assertTrue(dailyPrompt, dailyPrompt.contains("com.obot.app"))
        assertTrue(
            "长选项页应优先提示搜索框 type 直输: $dailyPrompt",
            dailyPrompt.contains("车站") && dailyPrompt.contains("搜索框") && dailyPrompt.contains("type"),
        )
        assertTrue(
            "同屏同名控件必须强制 @编号: $dailyPrompt",
            dailyPrompt.contains("同名") && dailyPrompt.contains("@编号"),
        )

        // DEV_TEST 白名单限制保持不退化
        assertFalse(AgentPackages.isPackageAllowed("com.tencent.mm", AgentScopeMode.DEV_TEST))
        assertTrue(AgentPackages.isPackageAllowed(AgentPackages.TEST_APP, AgentScopeMode.DEV_TEST))

        val req = JSONObject(
            VlmRequestBuilder.build(
                config().copy(scopeMode = AgentScopeMode.DAILY),
                "发送评价",
                AgentFrameView("QUJD", 1080, 2400),
                ObservationView(
                    foregroundPackage = AgentPackages.SELF_APP,
                    lastActionSummary = "tap(500, 300) 已执行",
                    screenChangedSinceLastAction = false,
                    callBannerPresent = true,
                    callBannerHint = "顶栏存在来电悬浮横幅（禁点区域：(0,0)-(1000,180)），严禁点击或滑动该区域",
                    selfAppForeground = true,
                ),
                emptyList(),
                3,
                9L,
            )
        )
        val userText = req.getJSONArray("messages")
            .getJSONObject(1)
            .getJSONArray("content")
            .getJSONObject(0)
            .getString("text")
        assertTrue(userText, userText.contains("上一步动作：tap(500, 300) 已执行"))
        assertTrue(userText, userText.contains("上一步动作后画面是否变化：否"))
        assertTrue(userText, userText.contains("禁止假装") || userText.contains("严禁假装"))
        assertTrue(userText, userText.contains("来电悬浮横幅"))
        assertTrue(userText, userText.contains("自身界面"))

        // 画面变化为是时也清晰回传到上下文
        val changedReq = JSONObject(
            VlmRequestBuilder.build(
                config().copy(scopeMode = AgentScopeMode.DAILY),
                "发送评价",
                AgentFrameView("QUJD", 1080, 2400),
                ObservationView(
                    foregroundPackage = "com.sankuai.meituan",
                    lastActionSummary = "tap(300, 400) 已执行",
                    screenChangedSinceLastAction = true,
                ),
                emptyList(),
                2,
                2L,
            )
        )
        val changedText = changedReq.getJSONArray("messages")
            .getJSONObject(1)
            .getJSONArray("content")
            .getJSONObject(0)
            .getString("text")
        assertTrue(changedText, changedText.contains("上一步动作：tap(300, 400) 已执行"))
        assertTrue(changedText, changedText.contains("上一步动作后画面是否变化：是"))
    }

    // t0143：旧「截断为期望语义」用例整体替换——越界坐标改为拒绝并类型化回喂，
    // 不再静默截断到底边误触。保留帧序号/思考透传断言。
    @Test
    fun `parse rejects out of range tap coordinates and keeps frame sequence`() {
        val content = JSONObject().put("thought", "点击").put("frame_seq", 7).put(
            "action", JSONObject().put("type", "tap").put("x", 1200).put("y", -5)
        )
        val decision = ActionParser.parse(response(content))
        assertNull(decision.action)
        assertEquals(ActionErrorCode.COORDINATE_OUT_OF_RANGE, decision.actionError?.code)
        assertEquals(7L, decision.frameSeq)
        assertEquals("点击", decision.thought)
    }

    @Test
    fun `coordinate rejection covers all coordinate entry points`() {
        fun parseAction(action: JSONObject): Decision =
            ActionParser.parse(response(JSONObject().put("frame_seq", 1).put("action", action)))

        val pixelTap = parseAction(JSONObject().put("type", "tap").put("x", 500).put("y", 1638))
        assertEquals(ActionErrorCode.COORDINATE_OUT_OF_RANGE, pixelTap.actionError?.code)
        assertNull(pixelTap.action)

        val longPress = parseAction(JSONObject().put("type", "long_press").put("x", 1200).put("y", 100))
        assertEquals(ActionErrorCode.COORDINATE_OUT_OF_RANGE, longPress.actionError?.code)

        val typeAction = parseAction(
            JSONObject().put("type", "type").put("text", "你好").put("x", 1200).put("y", 100),
        )
        assertEquals(ActionErrorCode.COORDINATE_OUT_OF_RANGE, typeAction.actionError?.code)

        val swipe = parseAction(
            JSONObject().put("type", "swipe")
                .put("x1", 100).put("y1", 200).put("x2", 1200).put("y2", 300),
        )
        assertEquals(ActionErrorCode.COORDINATE_OUT_OF_RANGE, swipe.actionError?.code)

        val tapElement = parseAction(
            JSONObject().put("type", "tap_element").put("target", "@2").put("x", 1200).put("y", 100),
        )
        assertEquals(ActionErrorCode.COORDINATE_OUT_OF_RANGE, tapElement.actionError?.code)

        val negative = parseAction(JSONObject().put("type", "tap").put("x", -1).put("y", 100))
        assertEquals(ActionErrorCode.COORDINATE_OUT_OF_RANGE, negative.actionError?.code)

        val edgeValid = parseAction(JSONObject().put("type", "tap").put("x", 0).put("y", 1000))
        assertEquals(AgentAction.Tap(0, 1000), edgeValid.action)
        assertNull(longPress.action)
        assertNull(typeAction.action)
        assertNull(swipe.action)
        assertNull(tapElement.action)
        assertNull(negative.action)
        assertNull(pixelTap.action)
    }

    // t0143 f0001：浮点坐标判界以原始浮点值进行，不先截断；浮点字符串越界同样拒绝。
    @Test
    fun `parse rejects fractional out of range coordinates`() {
        fun parseAction(action: JSONObject): Decision =
            ActionParser.parse(response(JSONObject().put("frame_seq", 1).put("action", action)))

        val floatTap = parseAction(JSONObject().put("type", "tap").put("x", 1000.9).put("y", 500))
        assertEquals(ActionErrorCode.COORDINATE_OUT_OF_RANGE, floatTap.actionError?.code)
        assertNull(floatTap.action)

        val negativeFloat = parseAction(JSONObject().put("type", "tap").put("x", -0.5).put("y", 500))
        assertEquals(ActionErrorCode.COORDINATE_OUT_OF_RANGE, negativeFloat.actionError?.code)

        val floatString = parseAction(JSONObject().put("type", "tap").put("x", "1638.0").put("y", 500))
        assertEquals(ActionErrorCode.COORDINATE_OUT_OF_RANGE, floatString.actionError?.code)

        val inRangeFraction = parseAction(JSONObject().put("type", "tap").put("x", 500.9).put("y", 100))
        assertEquals(AgentAction.Tap(500, 100), inRangeFraction.action)
    }

    @Test
    fun `swipe every coordinate and alias keys are range checked`() {
        fun parseSwipe(action: JSONObject): Decision =
            ActionParser.parse(response(JSONObject().put("frame_seq", 1).put("action", action)))

        val base = JSONObject().put("type", "swipe").put("x1", 100).put("y1", 200).put("x2", 300).put("y2", 400)
        val x1Bad = parseSwipe(JSONObject(base.toString()).put("x1", 1200))
        assertEquals(ActionErrorCode.COORDINATE_OUT_OF_RANGE, x1Bad.actionError?.code)
        assertNull(x1Bad.action)
        val y1Bad = parseSwipe(JSONObject(base.toString()).put("y1", -5))
        assertEquals(ActionErrorCode.COORDINATE_OUT_OF_RANGE, y1Bad.actionError?.code)
        assertNull(y1Bad.action)
        val y2Bad = parseSwipe(JSONObject(base.toString()).put("y2", 1001))
        assertEquals(ActionErrorCode.COORDINATE_OUT_OF_RANGE, y2Bad.actionError?.code)
        assertNull(y2Bad.action)
        val alias = JSONObject().put("type", "swipe")
            .put("start_x", 1200).put("start_y", 200).put("end_x", 300).put("end_y", 400)
        val aliasBad = parseSwipe(alias)
        assertEquals(ActionErrorCode.COORDINATE_OUT_OF_RANGE, aliasBad.actionError?.code)
        assertNull(aliasBad.action)
        val aliasY = JSONObject().put("type", "swipe")
            .put("start_x", 100).put("start_y", 200).put("end_x", 300).put("end_y", -1)
        assertEquals(ActionErrorCode.COORDINATE_OUT_OF_RANGE, parseSwipe(aliasY).actionError?.code)
    }

    @Test
    fun `chain action out of range rejects whole decision`() {
        val content = JSONObject().put("frame_seq", 3).put(
            "actions",
            JSONArray()
                .put(JSONObject().put("type", "tap").put("x", 100).put("y", 200))
                .put(JSONObject().put("type", "tap").put("x", 1200).put("y", 200))
                .put(JSONObject().put("type", "tap").put("x", 300).put("y", 200)),
        )
        val decision = ActionParser.parse(response(content))
        assertEquals(ActionErrorCode.COORDINATE_OUT_OF_RANGE, decision.actionError?.code)
        assertNull(decision.action)
        assertTrue(decision.actions.isEmpty())
    }

    @Test
    fun `long press edge coordinates are valid`() {
        val decision = ActionParser.parse(
            response(
                JSONObject().put("frame_seq", 1).put(
                    "action",
                    JSONObject().put("type", "long_press").put("x", 0).put("y", 1000),
                ),
            ),
        )
        assertEquals(AgentAction.LongPress(0, 1000, AgentAction.LongPress.DEFAULT_LONG_PRESS_MS), decision.action)
    }

    @Test
    fun `parse finish and ask_user decisions`() {
        val finish = ActionParser.parse(
            response(JSONObject().put("action", JSONObject().put("type", "finish")).put("reply", "完成"))
        )
        assertEquals(AgentAction.Finish, finish.action)
        assertEquals("完成", finish.reply)

        val ask = ActionParser.parse(response(JSONObject().put("ask_user", "请确认付款")))
        assertEquals("请确认付款", ask.askUser)
        assertTrue(ask.action == null)
    }

    @Test
    fun `risk response is parsed without an action`() {
        val decision = ActionParser.parse(
            response(JSONObject().put("risk", true).put("thought", "支付界面"))
        )
        assertTrue(decision.risk)
        assertTrue(decision.action == null)
        assertNull(decision.reply)
        assertNull(decision.riskKind)
    }

    @Test
    fun `risk response preserves contextual reply and explicit confirm kind`() {
        val reply = "已选好热奶茶并来到支付页，请本人核对金额后完成付款"
        val decision = ActionParser.parse(
            response(
                JSONObject()
                    .put("risk", true)
                    .put("risk_kind", "confirm")
                    .put("thought", "已到收银台")
                    .put("reply", reply)
            )
        )
        assertTrue(decision.risk)
        assertEquals(reply, decision.reply)
        assertEquals(RiskHandoffKind.CONFIRM, decision.riskKind)
        assertTrue(decision.action == null)
    }

    @Test
    fun `risk response infers safety kind from contextual reply without explicit kind`() {
        val decision = ActionParser.parse(
            response(
                JSONObject()
                    .put("risk", true)
                    .put("thought", "密码输入页面")
                    .put("reply", "检测到密码输入框，请本人输入密码后继续")
            )
        )
        assertEquals(RiskHandoffKind.SAFETY, decision.riskKind)
    }

    @Test
    fun `risk response without kind prefers safety wording over bare confirm`() {
        val decision = ActionParser.parse(
            response(
                JSONObject()
                    .put("risk", true)
                    .put("thought", "界面受保护")
                    .put("reply", "受系统保护，请确认后继续")
            )
        )
        assertTrue(decision.risk)
        assertEquals(RiskHandoffKind.SAFETY, decision.riskKind)
        assertEquals("受系统保护，请确认后继续", decision.reply)
    }

    @Test
    fun `prompt guides checkout handoff only when risk guard is enabled`() {
        val guarded = PromptAssembler.assembleSystemPrompt(AgentScopeMode.DAILY, riskGuardEnabled = true)
        assertTrue(guarded.contains("待付款"))
        assertTrue(guarded.contains("risk_kind"))
        assertTrue(guarded.contains("confirm"))
        assertTrue(guarded.contains("reply"))
        assertTrue("提示词须约束 reply 在 80 字以内: $guarded", guarded.contains("80 字"))

        val open = PromptAssembler.assembleSystemPrompt(AgentScopeMode.DAILY, riskGuardEnabled = false)
        assertFalse(open.contains("risk_kind"))
        assertFalse(open.contains("待付款"))
    }

    @Test
    fun `fenced json and nested action object are accepted`() {
        val content = "```json\n{\"action\":{\"type\":\"key\",\"combo\":\"enter\"}}\n```"
        assertEquals(AgentAction.Key("enter"), ActionParser.parse(response(content)).action)
    }

    @Test
    fun `malformed responses yield explicit errors`() {
        assertEquals("invalid_response", ActionParser.parse("not json").error)
        assertEquals("empty_choices", ActionParser.parse("{}").error)
        assertEquals(
            "unknown_action:dance",
            ActionParser.parse(response(JSONObject().put("action", JSONObject().put("type", "dance")))).error
        )
    }

    @Test
    fun `action parser parses bounded actions array and rejects sequences exceeding max chain limit`() {
        val chainJson = JSONObject()
            .put("thought", "点击输入框并填入文字提交")
            .put("frame_seq", 11)
            .put(
                "actions",
                JSONArray()
                    .put(JSONObject().put("type", "tap").put("x", 300).put("y", 200))
                    .put(JSONObject().put("type", "type").put("text", "你好"))
                    .put(JSONObject().put("type", "tap").put("x", 850).put("y", 200))
            )
        val parsed = ActionParser.parse(response(chainJson))
        assertEquals(null, parsed.error)
        assertEquals(11L, parsed.frameSeq)
        assertEquals(
            listOf<AgentAction>(
                AgentAction.Tap(300, 200),
                AgentAction.Type("你好"),
                AgentAction.Tap(850, 200),
            ),
            parsed.resolvedActions(),
        )

        val exactMaxJson = JSONObject()
            .put("frame_seq", 12)
            .put(
                "actions",
                JSONArray().apply {
                    repeat(ActionParser.MAX_CHAIN_ACTIONS) { idx ->
                        if (idx < ActionParser.MAX_CHAIN_ACTIONS - 1) {
                            put(JSONObject().put("type", "tap").put("x", 100 + idx * 10).put("y", 200))
                        } else {
                            put(JSONObject().put("type", "finish"))
                        }
                    }
                }
            )
            .put("reply", "完成四步")
        val exactMaxParsed = ActionParser.parse(response(exactMaxJson))
        assertEquals(null, exactMaxParsed.error)
        assertEquals(ActionParser.MAX_CHAIN_ACTIONS, exactMaxParsed.resolvedActions().size)
        assertEquals(AgentAction.Finish, exactMaxParsed.resolvedActions().last())

        val finishNotLastJson = JSONObject()
            .put("frame_seq", 13)
            .put(
                "actions",
                JSONArray()
                    .put(JSONObject().put("type", "finish"))
                    .put(JSONObject().put("type", "tap").put("x", 200).put("y", 200))
            )
        assertEquals("finish_not_last", ActionParser.parse(response(finishNotLastJson)).error)

        val emptyActionsMissingSingle = JSONObject()
            .put("frame_seq", 14)
            .put("actions", JSONArray())
        assertEquals("missing_action", ActionParser.parse(response(emptyActionsMissingSingle)).error)

        val tooManyJson = JSONObject()
            .put("frame_seq", 15)
            .put(
                "actions",
                JSONArray().apply {
                    repeat(ActionParser.MAX_CHAIN_ACTIONS + 1) { idx ->
                        put(JSONObject().put("type", "tap").put("x", 100 + idx * 10).put("y", 200))
                    }
                }
            )
        val rejected = ActionParser.parse(response(tooManyJson))
        assertTrue(rejected.error.orEmpty().startsWith("too_many_actions"))
    }

    @Test
    fun `parsed multi-action json drives LocalAgentRuntime chain end to end`() {
        val frames = object : FrameSource {
            var current = AgentFrame(1L, "QUJD", "d1", 1L)
            override fun latest(): AgentFrame = current
            override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame {
                current = AgentFrame(seq + 1, "QUJD", "d${seq + 1}", seq + 1)
                return current
            }
        }
        var focused = false
        var textInBox = ""
        val executed = mutableListOf<AgentAction>()
        val responses = ArrayDeque(
            listOf(
                response(
                    JSONObject()
                        .put("thought", "点框填字并提交")
                        .put("frame_seq", 1)
                        .put(
                            "actions",
                            JSONArray()
                                .put(JSONObject().put("type", "tap").put("x", 350).put("y", 280))
                                .put(JSONObject().put("type", "type").put("text", "测试连发"))
                                .put(JSONObject().put("type", "tap").put("x", 850).put("y", 280))
                        )
                ),
                response(
                    JSONObject()
                        .put("frame_seq", 2)
                        .put("action", JSONObject().put("type", "finish"))
                        .put("reply", "JSON连发完成")
                ),
            )
        )
        val result = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 4, stuckThreshold = 2),
            frames = frames,
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(
                    foregroundPackage = "com.sankuai.meituan",
                    allowedPackage = true,
                    editableFields = listOf(EditableFieldState(textInBox, focused = focused, bounds = NormalizedRect(100, 240, 700, 320))),
                    clickableTargets = listOf(ClickableTarget("提交", NormalizedRect(780, 240, 940, 320))),
                )
                override fun elements(): List<String> = emptyList()
            },
            decider = object : Decider {
                override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision =
                    ActionParser.parse(responses.removeFirst())
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction): ExecutionResult {
                    executed += action
                    when (action) {
                        is AgentAction.Tap -> if (action.x == 350) focused = true
                        is AgentAction.Type -> textInBox = action.text
                        else -> Unit
                    }
                    return ExecutionResult(true)
                }
                override fun releaseAll() = Unit
            },
            feedback = object : AgentFeedback { override fun notify(message: String) = Unit },
            stop = HardStopController(),
        ).run("JSON直连连发并提交")

        assertEquals(LocalAgentRuntime.STATUS_FINISHED, result.status)
        assertEquals("JSON连发完成", result.reply)
        assertEquals(
            listOf<AgentAction>(
                AgentAction.Tap(350, 280),
                AgentAction.Type("测试连发"),
                AgentAction.Tap(850, 280),
            ),
            executed,
        )
    }

    @Test
    fun `request allows reasoning model budget and parser extracts json after think block`() {
        val req = JSONObject(
            VlmRequestBuilder.build(
                config(),
                "打开设置",
                AgentFrameView("QUJD", 1080, 2400),
                ObservationView("com.android.settings"),
                emptyList(),
                1,
                5L,
            )
        )
        assertTrue(req.getInt("max_tokens") >= 2048)

        val withThink = """
            <think>让我先看看当前界面。</think>
            思考完毕：```json
            {"thought":"向下浏览","frame_seq":5,"action":{"type":"swipe","x1":500,"y1":720,"x2":500,"y2":360}}
            ```
        """.trimIndent()
        val parsed = ActionParser.parse(response(withThink))
        assertEquals(null, parsed.error)
        assertEquals(AgentAction.Swipe(500, 720, 500, 360, 350), parsed.action)

        val truncated = ActionParser.parse(response("我先分析一下截图内容，但还没输出动作"))
        assertEquals("invalid_action_json", truncated.error)
    }

    @Test
    fun `vlm http client enforces explicit read and call timeouts beyond okio 10s default`() {
        val vlmClient = VlmClient.defaultHttpClient()
        assertTrue(vlmClient.readTimeoutMillis >= 60_000)
        assertTrue(vlmClient.callTimeoutMillis >= vlmClient.readTimeoutMillis)
    }

    @Test
    fun `action parser extracts nested finish reply, thought fallback, and launch app alias`() {
        val nestedReply = ActionParser.parse(
            response(
                JSONObject()
                    .put("frame_seq", 3)
                    .put("action", JSONObject().put("type", "finish").put("reply", "已确认原因"))
            )
        )
        assertEquals(AgentAction.Finish, nestedReply.action)
        assertEquals("已确认原因", nestedReply.reply)

        val thoughtFallback = ActionParser.parse(
            response(
                JSONObject()
                    .put("thought", "未能打开美团，未找到对应包名")
                    .put("frame_seq", 4)
                    .put("action", JSONObject().put("type", "finish"))
            )
        )
        assertEquals(AgentAction.Finish, thoughtFallback.action)
        assertEquals("未能打开美团，未找到对应包名", thoughtFallback.reply)

        val chainFallback = ActionParser.parse(
            response(
                JSONObject()
                    .put("thought", "已看完屏幕并结束")
                    .put("frame_seq", 5)
                    .put("actions", JSONArray().put(JSONObject().put("type", "finish")))
            )
        )
        assertEquals("已看完屏幕并结束", chainFallback.reply)

        val launchAlias = ActionParser.parse(
            response(
                JSONObject()
                    .put("frame_seq", 6)
                    .put("action", JSONObject().put("type", "launch").put("app", "美团"))
            )
        )
        assertEquals(AgentAction.Launch("美团"), launchAlias.action)
    }

    @Test
    fun `action parser supports mobile harness skill actions`() {
        val listApps = ActionParser.parse(
            response(JSONObject().put("frame_seq", 1).put("action", JSONObject().put("type", "list_apps").put("query", "美团")))
        )
        assertEquals(AgentAction.ListApps("美团"), listApps.action)

        val readScreen = ActionParser.parse(
            response(JSONObject().put("frame_seq", 2).put("action", JSONObject().put("type", "read_screen")))
        )
        assertEquals(AgentAction.ReadScreen, readScreen.action)

        val tapElem = ActionParser.parse(
            response(
                JSONObject().put("frame_seq", 3).put(
                    "action",
                    JSONObject().put("type", "tap_element").put("target", "团购").put("x", 420).put("y", 310)
                )
            )
        )
        assertEquals(AgentAction.TapElement("团购", 420, 310), tapElem.action)

        val remember = ActionParser.parse(
            response(
                JSONObject().put("frame_seq", 4).put(
                    "action",
                    JSONObject().put("type", "remember").put("key", "饮品偏好").put("value", "只喝果茶")
                )
            )
        )
        assertEquals(AgentAction.Remember("饮品偏好", "只喝果茶"), remember.action)
    }

    @Test
    fun `swipe parser aligns prompt x y schema, supports aliases and direction, clamps top status bar start, and rejects missing coords`() {
        val sysPrompt = VlmRequestBuilder.systemPrompt(AgentScopeMode.DAILY)
        assertTrue(sysPrompt.contains("\"x1\"") && sysPrompt.contains("\"y1\""))

        val xySwipe = ActionParser.parse(
            response(
                JSONObject().put("frame_seq", 1).put(
                    "action",
                    JSONObject().put("type", "swipe").put("x", 500).put("y", 720).put("x2", 500).put("y2", 360)
                )
            )
        )
        assertEquals(null, xySwipe.error)
        assertEquals(AgentAction.Swipe(500, 720, 500, 360, 350), xySwipe.action)

        val startEndSwipe = ActionParser.parse(
            response(
                JSONObject().put("frame_seq", 2).put(
                    "action",
                    JSONObject().put("type", "swipe")
                        .put("start_x", 480).put("start_y", 700).put("end_x", 480).put("end_y", 340).put("duration_ms", 420)
                )
            )
        )
        assertEquals(AgentAction.Swipe(480, 700, 480, 340, 420), startEndSwipe.action)

        val fromToSwipe = ActionParser.parse(
            response(
                JSONObject().put("frame_seq", 3).put(
                    "action",
                    JSONObject().put("type", "swipe")
                        .put("from_x", 520).put("from_y", 680).put("to_x", 520).put("to_y", 300)
                )
            )
        )
        assertEquals(AgentAction.Swipe(520, 680, 520, 300, 350), fromToSwipe.action)

        val dirSwipeUp = ActionParser.parse(
            response(JSONObject().put("frame_seq", 4).put("action", JSONObject().put("type", "swipe").put("direction", "up")))
        )
        assertEquals(AgentAction.Swipe(500, 720, 500, 360, 350), dirSwipeUp.action)

        val scrollDownContent = ActionParser.parse(
            response(JSONObject().put("frame_seq", 5).put("action", JSONObject().put("type", "scroll").put("direction", "down")))
        )
        assertEquals(AgentAction.Swipe(500, 720, 500, 360, 350), scrollDownContent.action)

        val topShadeSwipe = ActionParser.parse(
            response(
                JSONObject().put("frame_seq", 6).put(
                    "action",
                    JSONObject().put("type", "swipe").put("x1", 500).put("y1", 10).put("x2", 500).put("y2", 400)
                )
            )
        )
        val clamped = topShadeSwipe.action as AgentAction.Swipe
        assertTrue("向下滑动起点必须避开顶部状态栏区域: $clamped", clamped.y1 >= 80 && clamped.y2 > clamped.y1)

        val missingTap = ActionParser.parse(
            response(JSONObject().put("frame_seq", 7).put("action", JSONObject().put("type", "tap").put("x", 500)))
        )
        assertEquals("missing_coordinates", missingTap.error)

        val missingSwipe = ActionParser.parse(
            response(JSONObject().put("frame_seq", 8).put("action", JSONObject().put("type", "swipe").put("x2", 500).put("y2", 360)))
        )
        assertEquals("missing_swipe_coordinates", missingSwipe.error)
    }
}
