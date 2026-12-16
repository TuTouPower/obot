package com.obot.app.agent

import com.obot.app.input.InputFieldSnapshot
import com.obot.app.input.InputRoute
import com.obot.app.input.NodeFieldInspector
import com.obot.app.input.NodeTextWriter
import com.obot.app.input.NormalizedPoint
import com.obot.app.input.PointerTapper
import com.obot.app.input.SubmitActionLocator
import com.obot.app.input.TextInputException
import com.obot.app.input.TextInputOptions
import com.obot.app.input.TextInputRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RiskGuardToggleTest {
    private class FakeActuator : Actuator {
        val actions = mutableListOf<AgentAction>()
        override fun execute(action: AgentAction): ExecutionResult {
            actions += action
            return ExecutionResult(true)
        }

        override fun releaseAll() = Unit
    }

    private class FakeDecider(private val decisions: MutableList<Decision>) : Decider {
        override fun decide(
            goal: String,
            frame: AgentFrame,
            observation: ObservationView,
            memory: List<String>,
            step: Int,
        ): Decision {
            val next = if (decisions.size > 1) decisions.removeAt(0) else decisions.first()
            return if (next.frameSeq == null) next.copy(frameSeq = frame.seq) else next
        }
    }

    private class FakeObserver(var snapshot: UiSnapshot) : UiObserver {
        override fun snapshot(): UiSnapshot = snapshot
        override fun elements(): List<String> = listOf("btn")
    }

    private class FakeFeedback : AgentFeedback {
        val messages = mutableListOf<String>()
        override fun notify(message: String) { messages += message }
    }

    @Test
    fun `risk guard keeps lock screen as hard floor when software guard is off`() {
        val config = AgentConfig(riskGuardEnabled = false)
        val snapshot = UiSnapshot(
            foregroundPackage = "com.tencent.mm",
            locked = false,
            secureFrame = true,
            passwordField = true,
            suspiciousText = "确认支付并输入密码",
            allowedPackage = false,
            incomingCall = true,
        )
        assertEquals(null, RiskGuard.reason(snapshot, riskGuardEnabled = false))
        assertEquals("设备已锁定", RiskGuard.reason(snapshot.copy(locked = true), riskGuardEnabled = false))
        assertNotNull(RiskGuard.reason(snapshot, riskGuardEnabled = true))
        assertTrue(config.riskGuardEnabled.not())
    }

    @Test
    fun `runtime executes password page when risk guard is disabled`() {
        val observer = FakeObserver(
            UiSnapshot(
                foregroundPackage = "com.tencent.mm",
                secureFrame = true,
                passwordField = true,
                suspiciousText = "确认支付",
                allowedPackage = false,
            ),
        )
        val actuator = FakeActuator()
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 3, stuckThreshold = 2, riskGuardEnabled = false),
            frames = object : FrameSource {
                override fun latest(): AgentFrame = AgentFrame(1, "b64", "d1", 1)
                override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame =
                    AgentFrame(seq + 1, "b64", "d${seq + 1}", seq + 1)
            },
            observer = observer,
            decider = FakeDecider(mutableListOf(Decision(action = AgentAction.Tap(10, 20), frameSeq = 1, risk = true))),
            actuator = actuator,
            feedback = FakeFeedback(),
            stop = HardStopController(),
        )
        val result = runtime.run("打开微信支付")
        assertTrue(result.status != LocalAgentRuntime.STATUS_BLOCKED_RISK)
        assertEquals(listOf<AgentAction>(AgentAction.Tap(10, 20)), actuator.actions.take(1))
    }

    @Test
    fun `dev test package fence stays enforced when risk guard is off`() {
        val actuator = FakeActuator()
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(
                maxSteps = 3,
                stuckThreshold = 2,
                riskGuardEnabled = false,
                scopeMode = AgentScopeMode.DEV_TEST,
            ),
            frames = object : FrameSource {
                override fun latest(): AgentFrame = AgentFrame(1, "b64", "d1", 1)
                override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame? = null
            },
            observer = FakeObserver(UiSnapshot("com.tencent.mm", allowedPackage = false)),
            decider = FakeDecider(mutableListOf(Decision(action = AgentAction.Tap(10, 20), frameSeq = 1))),
            actuator = actuator,
            feedback = FakeFeedback(),
            stop = HardStopController(),
        )
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, runtime.run("点击").status)
        assertTrue(actuator.actions.isEmpty())
    }

    @Test
    fun `runtime still stops on lock screen when risk guard is disabled`() {
        val actuator = FakeActuator()
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 3, stuckThreshold = 2, riskGuardEnabled = false),
            frames = object : FrameSource {
                override fun latest(): AgentFrame = AgentFrame(1, "b64", "d1", 1)
                override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame? = null
            },
            observer = FakeObserver(UiSnapshot(AgentPackages.TEST_APP, locked = true)),
            decider = FakeDecider(mutableListOf(Decision(action = AgentAction.Tap(10, 20), frameSeq = 1, risk = true))),
            actuator = actuator,
            feedback = FakeFeedback(),
            stop = HardStopController(),
        )
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, runtime.run("点击").status)
        assertTrue(actuator.actions.isEmpty())
    }

    @Test
    fun `guardrail releases call banner and self app zones only when risk zones are off`() {
        val action = AgentAction.Tap(10, 20)
        val banner = UiSnapshot(AgentPackages.SETTINGS, callBannerRegions = listOf(NormalizedRect(0, 0, 100, 100)))
        assertTrue(ActionGuardrailState(enforceRiskZones = false).evaluateBeforeExecute(action, banner) is GuardOutcome.Allow)
        assertTrue(ActionGuardrailState(enforceRiskZones = true).evaluateBeforeExecute(action, banner) is GuardOutcome.BlockRiskImmediate)

        val self = UiSnapshot(AgentPackages.SELF_APP)
        assertTrue(ActionGuardrailState(enforceRiskZones = false).evaluateBeforeExecute(action, self) is GuardOutcome.Allow)
        assertTrue(ActionGuardrailState(enforceRiskZones = true).evaluateBeforeExecute(action, self) is GuardOutcome.BlockRecoverable)
    }

    @Test
    fun `target resolver exposes password fields only when explicitly allowed`() {
        val password = IndexedElement(
            ref = "@1",
            index = 1,
            zone = ScreenZone.CONTENT,
            role = "密码框",
            label = "***",
            centerX = 500,
            centerY = 300,
            bounds = NormalizedRect(100, 200, 900, 400),
            clickable = true,
            editable = true,
            password = true,
        )
        assertTrue(ElementTargetResolver.resolve("@1", listOf(password)) is TargetResolution.NotFound)
        val matched = ElementTargetResolver.resolve("@1", listOf(password), allowPasswordFields = true) as TargetResolution.Matched
        assertEquals(500, matched.centerX)
    }

    @Test
    fun `prompt no longer instructs stopping on password or payment when risk guard is off`() {
        val guarded = PromptAssembler.assembleSystemPrompt(AgentScopeMode.DAILY, riskGuardEnabled = true)
        assertTrue(guarded.contains("密码框"))
        assertTrue(guarded.contains("置 risk=true"))
        val open = PromptAssembler.assembleSystemPrompt(AgentScopeMode.DAILY, riskGuardEnabled = false)
        assertFalse(open.contains("检测到支付、转账、密码、删除"))
        assertFalse(open.contains("禁止对本应用界面元素下发点击"))
        assertTrue(open.contains("风险拦截已关闭"))
    }

    @Test
    fun `text router permits password clear write readback and submit when explicitly allowed`() {
        val pointer = object : PointerTapper {
            val taps = mutableListOf<Pair<Int, Int>>()
            override fun tap(x: Int, y: Int) { taps += x to y }
            override fun longPress(x: Int, y: Int, durationMs: Int) = Unit
        }
        val writer = object : NodeTextWriter {
            var text = ""
            override fun available(): Boolean = true
            override fun write(text: String): Boolean {
                this.text = text
                return true
            }

            override fun focusedInputCenter(): NormalizedPoint? = NormalizedPoint(500, 500)
        }
        val inspector = object : NodeFieldInspector {
            override fun inspectTargetField(targetPoint: NormalizedPoint?): InputFieldSnapshot =
                InputFieldSnapshot(true, null, isPassword = true)
            override fun refreshAndReadback(targetPoint: NormalizedPoint?): InputFieldSnapshot =
                InputFieldSnapshot(true, "••••••••••", isPassword = true)
            override fun clearFocusedField(): Boolean {
                writer.text = ""
                return true
            }
        }
        val router = TextInputRouter(
            pointer = pointer,
            nodeWriter = writer,
            fieldInspector = inspector,
            submitLocator = object : SubmitActionLocator {
                override fun findPageSubmitButton(): NormalizedPoint = NormalizedPoint(100, 900)
                override fun findSoftKeyboardActionKey(): NormalizedPoint? = null
            },
            passwordFieldsAllowed = { true },
            sleeper = { },
        )
        val receipt = router.dispatchWithReceipt(
            text = "secret-123",
            options = TextInputOptions(clearFirst = true, submit = true),
        )
        assertEquals(InputRoute.NODE_SET_TEXT, receipt.route)
        // AC-0002(t0135)：密码框掩码只能确认非空、不能核验内容，独立状态回执不得冒充 verified/回读一致。
        assertFalse(receipt.verified)
        assertTrue(receipt.maskedUnverified)
        assertTrue(receipt.countsAsCommitted())
        assertTrue(receipt.formatHonestSummary("secret-123").contains("仅确认非空"))
        assertFalse(receipt.formatHonestSummary("secret-123").contains("回读一致"))
        assertTrue(receipt.submitted)
        assertEquals("secret-123", writer.text)
    }

    @Test
    fun `masked password receipt distinguishes stale nonempty from empty mismatch`() {
        var buffer = "old-secret"
        val taps = mutableListOf<Pair<Int, Int>>()
        val writer = object : NodeTextWriter {
            override fun available(): Boolean = true
            override fun write(text: String): Boolean = true // 静默丢弃：框内仍为旧值
            override fun focusedInputCenter(): NormalizedPoint? = NormalizedPoint(500, 500)
        }
        val inspector = object : NodeFieldInspector {
            override fun inspectTargetField(targetPoint: NormalizedPoint?): InputFieldSnapshot =
                InputFieldSnapshot(true, null, isPassword = true)
            override fun refreshAndReadback(targetPoint: NormalizedPoint?): InputFieldSnapshot =
                InputFieldSnapshot(true, if (buffer.isEmpty()) "" else "••••••", isPassword = true)
            override fun clearFocusedField(): Boolean = false
        }
        val router = TextInputRouter(
            pointer = object : PointerTapper {
                override fun tap(x: Int, y: Int) { taps += x to y }
                override fun longPress(x: Int, y: Int, durationMs: Int) = Unit
            },
            nodeWriter = writer,
            fieldInspector = inspector,
            submitLocator = object : SubmitActionLocator {
                override fun findPageSubmitButton(): NormalizedPoint = NormalizedPoint(100, 900)
                override fun findSoftKeyboardActionKey(): NormalizedPoint? = null
            },
            passwordFieldsAllowed = { true },
            sleeper = { },
        )

        // clear_first=false 且写入被静默丢弃：框内旧掩码非空，只算「非空未核验」，允许提交但不得谎报核验。
        val stale = router.dispatchWithReceipt(
            text = "new-secret",
            options = TextInputOptions(clearFirst = false, submit = true),
        )
        assertFalse(stale.verified)
        assertTrue(stale.maskedUnverified)
        assertTrue(stale.submitted)
        assertTrue(taps.contains(100 to 900))
        assertFalse(stale.formatHonestSummary("new-secret").contains("回读一致"))

        // 掩码为空则确实未写入：不一致态，不得提交。
        taps.clear()
        buffer = ""
        val empty = router.dispatchWithReceipt(
            text = "1234",
            options = TextInputOptions(clearFirst = false, submit = true),
        )
        assertFalse(empty.verified)
        assertFalse(empty.maskedUnverified)
        assertFalse(empty.submitted)
        assertTrue(empty.formatHonestSummary("1234").contains("回读不一致"))
    }

    @Test
    fun `call banner hint follows the risk guard switch`() {
        val bannerSnap = UiSnapshot(
            AgentPackages.TEST_APP,
            callBannerRegions = listOf(NormalizedRect(0, 0, 1000, 180)),
        )
        fun hint(enabled: Boolean): String? {
            val runtime = AgentObservationRuntime(
                config = AgentRunConfig(maxSteps = 3, stuckThreshold = 2, riskGuardEnabled = enabled),
                frames = object : FrameSource {
                    override fun latest(): AgentFrame = AgentFrame(1, "b64", "d1", 1)
                    override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame? = null
                },
                observer = FakeObserver(bannerSnap),
                feedback = FakeFeedback(),
                stop = HardStopController(),
                toolbox = object : HarnessToolbox {},
            )
            return runtime.buildObservation(bannerSnap, AgentLoopSession(enabled)).callBannerHint
        }

        assertTrue(hint(true)!!.contains("严禁点击"))
        val open = hint(false)!!
        assertTrue(open.contains("来电悬浮横幅"))
        assertFalse("拦截关闭后提示词不得继续禁止点击来电横幅：$open", open.contains("严禁"))
        assertTrue(open.contains("风险拦截已关闭"))
    }

    @Test
    fun `text router rejects password writes with clear first while risk guard stays on`() {
        val writer = object : NodeTextWriter {
            var writes = 0
            override fun available(): Boolean = true
            override fun write(text: String): Boolean {
                writes++
                return true
            }

            override fun focusedInputCenter(): NormalizedPoint? = NormalizedPoint(500, 500)
        }
        var clears = 0
        val inspector = object : NodeFieldInspector {
            override fun inspectTargetField(targetPoint: NormalizedPoint?): InputFieldSnapshot =
                InputFieldSnapshot(true, null, isPassword = true)
            override fun refreshAndReadback(targetPoint: NormalizedPoint?): InputFieldSnapshot =
                InputFieldSnapshot(true, "••••••••••", isPassword = true)
            override fun clearFocusedField(): Boolean {
                clears++
                // 与真实 AccessibilityNodeFieldInspector 一致：风险拦截开启时密码框清空同样被拒绝。
                return false
            }
        }
        val router = TextInputRouter(
            pointer = object : PointerTapper {
                override fun tap(x: Int, y: Int) = Unit
                override fun longPress(x: Int, y: Int, durationMs: Int) = Unit
            },
            nodeWriter = writer,
            fieldInspector = inspector,
            submitLocator = object : SubmitActionLocator {
                override fun findPageSubmitButton(): NormalizedPoint = NormalizedPoint(100, 900)
                override fun findSoftKeyboardActionKey(): NormalizedPoint? = null
            },
            passwordFieldsAllowed = { false },
            sleeper = { },
        )

        // clear_first 不是绕过风险拦截的豁免：开启拦截时绝不能向密码框写入任何文本。
        val error = assertThrows(TextInputException::class.java) {
            router.dispatchWithReceipt(
                text = "secret-123",
                options = TextInputOptions(clearFirst = true, submit = true),
            )
        }
        assertEquals(ActionErrorCode.PASSWORD_FIELD_RESTRICTED, error.errorCode)
        assertEquals(0, writer.writes)
        assertEquals(0, clears)

        // 纯清空动作（空文本 + clear_first）由输入框策略裁决：路由器不得擅自写入文本。
        val cleared = router.dispatchWithReceipt(
            text = "",
            options = TextInputOptions(clearFirst = true),
        )
        assertEquals(InputRoute.EMPTY, cleared.route)
        assertEquals(1, clears)
        assertEquals(0, writer.writes)
    }

    @Test
    fun `fast path home and back escape unlocked password screen while staying blocked when locked`() {
        val unlockedPwdObserver = FakeObserver(
            UiSnapshot(
                foregroundPackage = "com.tencent.mm",
                passwordField = true,
                allowedPackage = false,
            ),
        )
        val actuator = FakeActuator()
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 2, stuckThreshold = 2, riskGuardEnabled = true),
            frames = object : FrameSource {
                override fun latest(): AgentFrame? = null
                override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame? = null
            },
            observer = unlockedPwdObserver,
            decider = FakeDecider(mutableListOf()),
            actuator = actuator,
            feedback = FakeFeedback(),
            stop = HardStopController(),
        )
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, runtime.run("回到桌面").status)
        assertEquals(listOf<AgentAction>(AgentAction.Home), actuator.actions)

        val lockedRuntime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 2, stuckThreshold = 2, riskGuardEnabled = true),
            frames = object : FrameSource {
                override fun latest(): AgentFrame? = null
                override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame? = null
            },
            observer = FakeObserver(UiSnapshot("com.tencent.mm", locked = true)),
            decider = FakeDecider(mutableListOf()),
            actuator = FakeActuator(),
            feedback = FakeFeedback(),
            stop = HardStopController(),
        )
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, lockedRuntime.run("返回").status)
    }

    @Test
    fun `on-device runtime checkRiskPause resolves app alias before granting launch escape`() {
        val mmSnap = UiSnapshot("com.tencent.mm", allowedPackage = false)
        val toolbox = object : HarnessToolbox {
            override fun resolveLaunchPackage(target: String): String? = when (target.trim()) {
                "微信" -> "com.tencent.mm"
                "欧宝测试" -> AgentPackages.TEST_APP
                else -> target
            }
        }
        val obsRuntime = AgentObservationRuntime(
            config = AgentRunConfig(maxSteps = 2, stuckThreshold = 2, riskGuardEnabled = true, scopeMode = AgentScopeMode.DEV_TEST),
            frames = object : FrameSource {
                override fun latest(): AgentFrame? = null
                override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame? = null
            },
            observer = FakeObserver(mmSnap),
            feedback = FakeFeedback(),
            stop = HardStopController(),
            toolbox = toolbox,
        )
        val sameAppResult = obsRuntime.checkRiskPause(mmSnap, session = null, action = AgentAction.Launch("微信"))
        assertEquals("中文名解析为当前风险前景包时 DEV_TEST 围栏应拦截", LocalAgentRuntime.STATUS_BLOCKED_RISK, sameAppResult?.status)
        val escapeResult = obsRuntime.checkRiskPause(mmSnap, session = null, action = AgentAction.Launch("欧宝测试"))
        org.junit.Assert.assertNull("切往外部允许包中文名时应放行逃逸", escapeResult)

        // 同时验证闭环运行（含 FastPath / Decider）不会放行解析后仍为当前风险包的 Launch("微信")。
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 2, stuckThreshold = 2, riskGuardEnabled = true, scopeMode = AgentScopeMode.DEV_TEST),
            frames = object : FrameSource {
                override fun latest(): AgentFrame = AgentFrame(1, "b64", "d1", 1)
                override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame? = null
            },
            observer = FakeObserver(mmSnap),
            decider = FakeDecider(mutableListOf(Decision(action = AgentAction.Launch("微信"), frameSeq = 1))),
            actuator = FakeActuator(),
            feedback = FakeFeedback(),
            stop = HardStopController(),
            toolbox = toolbox,
        )
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, runtime.run("在当前页面尝试重开微信").status)
    }
}
