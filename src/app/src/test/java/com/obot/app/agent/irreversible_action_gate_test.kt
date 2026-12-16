package com.obot.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** t0112：不可逆动作分类、原始指令授权判定与确认闭环。 */
class IrreversibleActionGateTest {

    private fun snapshotWith(
        foregroundPackage: String = "com.example.files",
        label: String,
    ) = UiSnapshot(
        foregroundPackage = foregroundPackage,
        allowedPackage = true,
        clickableTargets = listOf(ClickableTarget(label, NormalizedRect(50, 150, 200, 250))),
    )

    private fun evaluate(
        action: AgentAction,
        snapshot: UiSnapshot,
        goal: String,
        enforceRiskZones: Boolean = true,
    ): GuardOutcome = ActionGuardrailState(enforceRiskZones)
        .evaluateBeforeExecute(action, snapshot, originalGoal = goal)

    @Test
    fun `delete tap without goal authorization requests confirmation`() {
        val outcome = evaluate(
            AgentAction.Tap(100, 200),
            snapshotWith(label = "删除"),
            goal = "整理文件夹",
        )
        val request = outcome as GuardOutcome.RequestConfirmation
        assertEquals(IrreversibleCategory.DELETE, request.category)
    }

    @Test
    fun `delete tap with explicit goal authorization is allowed`() {
        val outcome = evaluate(
            AgentAction.Tap(100, 200),
            snapshotWith(label = "删除"),
            goal = "删除旧文件",
        )
        assertEquals(GuardOutcome.Allow, outcome)
    }

    @Test
    fun `negated goal does not authorize delete`() {
        for (goal in listOf(
            "不要删除旧文件", "不删除任何文件", "不能删除旧文件",
            "没有删除旧文件", "不用删除旧文件", "尚未删除旧文件", "不要把里面的旧文件删除",
        )) {
            val outcome = evaluate(
                AgentAction.Tap(100, 200),
                snapshotWith(label = "删除"),
                goal = goal,
            )
            assertTrue("$goal 不应授权", outcome is GuardOutcome.RequestConfirmation)
        }
    }

    @Test
    fun `resume suffix after answer bracket does not authorize`() {
        val question = IrreversibleActionGate.confirmationQuestion(IrreversibleCategory.DELETE)
        val goal = "整理文件夹\n（上一步向用户确认：$question；用户补充回答：等下我看看）" +
            "本人已在当前页面完成验证或确认操作，请继续原任务"
        val outcome = evaluate(AgentAction.Tap(100, 200), snapshotWith(label = "删除"), goal = goal)
        assertTrue("恢复后缀不得计入回答授权", outcome is GuardOutcome.RequestConfirmation)
    }

    @Test
    fun `reading goals do not authorize send but addressed send does`() {
        val sendSnapshot = snapshotWith(label = "发送")
        for (goal in listOf("看看他发给了我什么消息", "把他发给我的记录打开看看", "提交给我核对一下")) {
            val outcome = evaluate(AgentAction.Tap(100, 200), sendSnapshot, goal = goal)
            assertTrue("$goal 不应授权发送", outcome is GuardOutcome.RequestConfirmation)
        }
        val allowed = evaluate(
            AgentAction.Tap(100, 200),
            sendSnapshot,
            goal = "发给小明一句话",
        )
        assertEquals(GuardOutcome.Allow, allowed)
    }

    @Test
    fun `clear label variant requests deletion confirmation`() {
        val outcome = evaluate(
            AgentAction.Tap(100, 200),
            snapshotWith(label = "清空"),
            goal = "整理文件夹",
        )
        assertEquals(
            IrreversibleCategory.DELETE,
            (outcome as GuardOutcome.RequestConfirmation).category,
        )
    }

    @Test
    fun `multi-round combined goal only trusts last answer segment`() {
        val question = IrreversibleActionGate.confirmationQuestion(IrreversibleCategory.DELETE)
        val goal = "整理文件夹\n（上一步向用户确认：$question；用户补充回答：确认删除）" +
            "\n（上一步向用户确认：$question；用户补充回答：等下我看看）"
        val outcome = evaluate(AgentAction.Tap(100, 200), snapshotWith(label = "删除"), goal = goal)
        assertTrue("含糊的最后一轮回答不得授权", outcome is GuardOutcome.RequestConfirmation)
    }

    @Test
    fun `negated cancel answer does not decline`() {
        val question = IrreversibleActionGate.confirmationQuestion(IrreversibleCategory.DELETE)
        val outcome = evaluate(
            AgentAction.Tap(100, 200),
            snapshotWith(label = "删除"),
            goal = "整理文件夹\n（上一步向用户确认：$question；用户补充回答：不要取消，确认删除）",
        )
        assertEquals(GuardOutcome.Allow, outcome)
    }

    @Test
    fun `report-style goal does not authorize send`() {
        val outcome = evaluate(
            AgentAction.Tap(100, 200),
            snapshotWith(label = "发送"),
            goal = "打开聊天看看他发了什么，告诉我",
        )
        assertEquals(
            IrreversibleCategory.SEND_MESSAGE,
            (outcome as GuardOutcome.RequestConfirmation).category,
        )
    }

    @Test
    fun `type submit without send authorization requests confirmation`() {
        val outcome = evaluate(
            AgentAction.Type("你好", submit = true),
            UiSnapshot(foregroundPackage = "com.example.chat", allowedPackage = true),
            goal = "打开聊天看看",
        )
        assertEquals(
            IrreversibleCategory.SEND_MESSAGE,
            (outcome as GuardOutcome.RequestConfirmation).category,
        )
    }

    @Test
    fun `unlabeled post-type send icon requests confirmation`() {
        val guard = ActionGuardrailState()
        val snapshot = UiSnapshot(
            foregroundPackage = "com.example.chat",
            allowedPackage = true,
            editableFields = listOf(
                EditableFieldState("你好", focused = true, bounds = NormalizedRect(60, 880, 800, 950)),
            ),
        )
        guard.recordExecuted(
            AgentAction.Type("你好"),
            ExecutionResult(true, textCommitted = true),
            snapshot,
        )
        val outcome = guard.evaluateBeforeExecute(
            AgentAction.Tap(890, 915),
            snapshot,
            originalGoal = "打开聊天看看",
        )
        assertEquals(
            IrreversibleCategory.SEND_MESSAGE,
            (outcome as GuardOutcome.RequestConfirmation).category,
        )
    }

    @Test
    fun `confirmation expiry boundary`() {
        val askedAt = 1_000_000L
        assertFalse(
            IrreversibleActionGate.isConfirmationExpired(
                askedAt, askedAt + IrreversibleActionGate.CONFIRMATION_TTL_MS - 1,
            ),
        )
        assertTrue(
            IrreversibleActionGate.isConfirmationExpired(
                askedAt, askedAt + IrreversibleActionGate.CONFIRMATION_TTL_MS,
            ),
        )
        assertFalse(IrreversibleActionGate.isConfirmationExpired(0L, Long.MAX_VALUE / 2))
        assertTrue(
            IrreversibleActionGate.isIrreversibleConfirmationQuestion(
                IrreversibleActionGate.confirmationQuestion(IrreversibleCategory.DELETE),
            ),
        )
        assertFalse(IrreversibleActionGate.isIrreversibleConfirmationQuestion("下一步怎么做？"))
    }

    @Test
    fun `permission grant tap requests confirmation unless goal authorizes`() {
        val snapshot = snapshotWith(
            foregroundPackage = "com.android.permissioncontroller",
            label = "允许",
        )
        val blocked = evaluate(AgentAction.Tap(100, 200), snapshot, goal = "打开应用看看")
        assertEquals(
            IrreversibleCategory.PERMISSION_GRANT,
            (blocked as GuardOutcome.RequestConfirmation).category,
        )
        val allowed = evaluate(AgentAction.Tap(100, 200), snapshot, goal = "允许定位权限")
        assertEquals(GuardOutcome.Allow, allowed)
    }

    @Test
    fun `publish tap is classified before send`() {
        val outcome = evaluate(
            AgentAction.Tap(100, 200),
            snapshotWith(label = "发布"),
            goal = "写一篇日记",
        )
        assertEquals(
            IrreversibleCategory.PUBLISH,
            (outcome as GuardOutcome.RequestConfirmation).category,
        )
    }

    @Test
    fun `send tap without goal authorization requests confirmation`() {
        val outcome = evaluate(
            AgentAction.Tap(100, 200),
            snapshotWith(label = "发送"),
            goal = "打开聊天页面看看",
        )
        assertEquals(
            IrreversibleCategory.SEND_MESSAGE,
            (outcome as GuardOutcome.RequestConfirmation).category,
        )
    }

    @Test
    fun `unbind tap follows its own category authorization`() {
        val snapshot = snapshotWith(label = "解绑")
        val blocked = evaluate(AgentAction.Tap(100, 200), snapshot, goal = "整理账号")
        assertEquals(
            IrreversibleCategory.UNBIND,
            (blocked as GuardOutcome.RequestConfirmation).category,
        )
        // 授权仅限本类别：删除授权不放行解绑
        val cross = evaluate(AgentAction.Tap(100, 200), snapshot, goal = "删除旧备份")
        assertTrue(cross is GuardOutcome.RequestConfirmation)
    }

    @Test
    fun `risk guard off bypasses irreversible gate`() {
        val outcome = evaluate(
            AgentAction.Tap(100, 200),
            snapshotWith(label = "删除"),
            goal = "整理文件夹",
            enforceRiskZones = false,
        )
        assertEquals(GuardOutcome.Allow, outcome)
    }

    @Test
    fun `combined goal cancellation declines and confirmation authorizes`() {
        val snapshot = snapshotWith(label = "删除")
        val question = IrreversibleActionGate.confirmationQuestion(IrreversibleCategory.DELETE)
        val cancelled = evaluate(
            AgentAction.Tap(100, 200),
            snapshot,
            goal = "整理文件夹\n（上一步向用户确认：$question；用户补充回答：取消）",
        )
        assertTrue(cancelled is GuardOutcome.DeclinedIrreversible)

        val confirmedBare = evaluate(
            AgentAction.Tap(100, 200),
            snapshot,
            goal = "整理文件夹\n（上一步向用户确认：$question；用户补充回答：确认）",
        )
        assertEquals(GuardOutcome.Allow, confirmedBare)

        val confirmedKeyword = evaluate(
            AgentAction.Tap(100, 200),
            snapshot,
            goal = "整理文件夹\n（上一步向用户确认：$question；用户补充回答：确认删除）",
        )
        assertEquals(GuardOutcome.Allow, confirmedKeyword)
    }

    // ---- 链上闭环（运行时 ask_user 终止与续跑放行） ----

    private class FakeFrames(initial: AgentFrame) : FrameSource {
        val frames = mutableListOf(initial)
        override fun latest(): AgentFrame? = frames.lastOrNull()
        override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame? {
            val frame = AgentFrame(seq + 1, "b64", "d${frames.size + 1}", seq + 1)
            frames += frame
            return frame
        }
    }

    private class FakeObserver(var snapshot: UiSnapshot) : UiObserver {
        override fun snapshot(): UiSnapshot = snapshot
        override fun observeIndexed(): IndexedObservation = IndexedObservation(
            foregroundPackage = snapshot.foregroundPackage,
            elements = listOf(IndexedElement.synthetic("删除", 100, 200)),
        )
        override fun elements(): List<String> = listOf("btn")
    }

    private class FakeDecider(private val script: MutableList<Decision>) : Decider {
        override fun decide(
            goal: String,
            frame: AgentFrame,
            observation: ObservationView,
            memory: List<String>,
            step: Int,
        ): Decision = script.removeAt(0).copy(frameSeq = frame.seq)
    }

    private class FakeActuator : Actuator {
        val actions = mutableListOf<AgentAction>()
        override fun execute(action: AgentAction): ExecutionResult {
            actions += action
            return ExecutionResult(true, "")
        }
        override fun releaseAll() = Unit
    }

    private class FakeFeedback : AgentFeedback {
        val messages = mutableListOf<String>()
        override fun notify(message: String) { messages += message }
    }

    private fun runtimeFixture(
        script: MutableList<Decision> = mutableListOf(
            Decision(action = AgentAction.Tap(100, 200)),
            Decision(action = AgentAction.Finish, reply = "完成"),
        ),
    ): Triple<LocalAgentRuntime, FakeActuator, FakeObserver> {
        val frames = FakeFrames(AgentFrame(1, "b64", "d1", 1))
        val snapshot = UiSnapshot(
            foregroundPackage = "com.example.files",
            allowedPackage = true,
            clickableTargets = listOf(ClickableTarget("删除", NormalizedRect(50, 150, 200, 250))),
        )
        val observer = FakeObserver(snapshot)
        val actuator = FakeActuator()
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(3, 2, frameTimeoutMs = 10),
            frames = frames,
            observer = observer,
            decider = FakeDecider(script),
            actuator = actuator,
            feedback = FakeFeedback(),
            stop = HardStopController(),
        )
        return Triple(runtime, actuator, observer)
    }

    @Test
    fun `runtime asks user and does not dispatch unauthorized delete`() {
        val (runtime, actuator, _) = runtimeFixture()
        val result = runtime.run("整理文件夹")
        assertEquals(LocalAgentRuntime.STATUS_ASK_USER, result.status)
        assertTrue(result.reply.contains("删除"))
        assertTrue("未授权删除不得下发外设", actuator.actions.isEmpty())
    }

    @Test
    fun `runtime dispatches delete after combined-goal confirmation`() {
        val (runtime, actuator, _) = runtimeFixture()
        val question = IrreversibleActionGate.confirmationQuestion(IrreversibleCategory.DELETE)
        val goal = "整理文件夹\n（上一步向用户确认：$question；用户补充回答：确认删除）"
        val result = runtime.run(goal)
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, result.status)
        assertEquals(listOf<AgentAction>(AgentAction.Tap(100, 200)), actuator.actions)
    }

    @Test
    fun `runtime semantic delete target is gated not hard blocked`() {
        val script = mutableListOf(
            Decision(action = AgentAction.TapElement("删除", fallbackX = 100, fallbackY = 200)),
            Decision(action = AgentAction.Finish, reply = "完成"),
        )
        val (unauthorizedRuntime, unauthorizedActuator, _) = runtimeFixture(script.map { it.copy() }.toMutableList())
        val asked = unauthorizedRuntime.run("整理文件夹")
        assertEquals(LocalAgentRuntime.STATUS_ASK_USER, asked.status)
        assertTrue(unauthorizedActuator.actions.isEmpty())

        val (authorizedRuntime, authorizedActuator, _) = runtimeFixture(script.map { it.copy() }.toMutableList())
        val done = authorizedRuntime.run("删除旧文件")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, done.status)
        assertEquals(listOf<AgentAction>(AgentAction.Tap(100, 200)), authorizedActuator.actions)
    }

    @Test
    fun `runtime terminates when user declines irreversible action`() {
        val (runtime, actuator, _) = runtimeFixture()
        val question = IrreversibleActionGate.confirmationQuestion(IrreversibleCategory.DELETE)
        val goal = "整理文件夹\n（上一步向用户确认：$question；用户补充回答：取消）"
        val result = runtime.run(goal)
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_DECISION, result.status)
        assertTrue(actuator.actions.isEmpty())
    }
}
