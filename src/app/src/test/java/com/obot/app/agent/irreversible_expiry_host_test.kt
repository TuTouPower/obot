package com.obot.app.agent

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * t0162：不可逆确认过期宿主接线直达（t0112 f0005 补测）。
 *
 * 经 `updateSessionForPreviewOrTest` 注入 ASKING 会话，以过去时间戳越过 TTL，
 * 直达 `submitFollowUpForApi` / `submitTypedFollowUp` 两续跑入口与过期墓碑，
 * 断言迟到回答不再授权续跑。纯函数 TTL 边界已由门禁单测锁定，本类只验宿主接线。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class IrreversibleExpiryHostTest {

    private lateinit var app: Context
    private lateinit var store: LocalAgentStore

    @Before
    fun setUp() {
        StandaloneAgentHost.resetForTest()
        app = RuntimeEnvironment.getApplication()
        store = LocalAgentStore(app, InMemorySecretStore())
    }

    @After
    fun tearDown() {
        StandaloneAgentHost.resetForTest()
    }

    private fun askingState(questionAtMs: Long, question: String = irreversibleQuestion()) =
        LiveSessionState(
            activeGoal = "删除旧文件",
            displayGoal = "删除旧文件",
            phase = CapsulePhase.ASKING,
            pendingQuestion = question,
            pendingQuestionAtMs = questionAtMs,
        )

    private fun irreversibleQuestion(): String =
        IrreversibleActionGate.confirmationQuestion(IrreversibleCategory.DELETE)

    private fun expiredAt(): Long =
        System.currentTimeMillis() - IrreversibleActionGate.CONFIRMATION_TTL_MS - 1_000

    @Test
    fun `api follow up rejects expired irreversible confirmation and sets tombstone`() {
        StandaloneAgentHost.updateSessionForPreviewOrTest(askingState(expiredAt()))
        assertTrue(StandaloneAgentHost.wasIrreversibleConfirmationExpired())

        var finished = false
        val accepted = StandaloneAgentHost.submitFollowUpForApi(app, "确认删除", store) { finished = true }

        assertFalse(accepted)
        assertFalse(finished)
        val state = StandaloneAgentHost.sessionState.value
        assertTrue(state.irreversibleExpired)
        assertEquals(CapsulePhase.HANDOFF, state.phase)
        assertFalse(StandaloneAgentHost.isTaskRunning())
    }

    @Test
    fun `late api answer after tombstone never resumes`() {
        StandaloneAgentHost.updateSessionForPreviewOrTest(askingState(expiredAt()))
        var finishedCount = 0
        assertFalse(StandaloneAgentHost.submitFollowUpForApi(app, "确认删除", store) { finishedCount++ })
        assertFalse(StandaloneAgentHost.submitFollowUpForApi(app, "确认删除", store) { finishedCount++ })

        assertEquals(0, finishedCount)
        val state = StandaloneAgentHost.sessionState.value
        assertTrue(state.irreversibleExpired)
        assertEquals(CapsulePhase.HANDOFF, state.phase)
        assertFalse(StandaloneAgentHost.isTaskRunning())
        assertTrue(StandaloneAgentHost.wasIrreversibleConfirmationExpired())
    }

    @Test
    fun `typed follow up rejects expired irreversible confirmation with status`() {
        StandaloneAgentHost.updateSessionForPreviewOrTest(askingState(expiredAt()))

        val statuses = mutableListOf<String>()
        StandaloneAgentHost.submitTypedFollowUp(app, "确认删除", store) { statuses += it }

        assertEquals(listOf("不可逆操作确认已过期，任务已终止"), statuses)
        assertTrue(StandaloneAgentHost.sessionState.value.irreversibleExpired)
        assertFalse(StandaloneAgentHost.isTaskRunning())
    }

    @Test
    fun `fresh irreversible asking and stale ordinary question are not expired`() {
        StandaloneAgentHost.updateSessionForPreviewOrTest(askingState(System.currentTimeMillis()))
        assertFalse(StandaloneAgentHost.wasIrreversibleConfirmationExpired())

        StandaloneAgentHost.updateSessionForPreviewOrTest(
            askingState(expiredAt(), question = "请确认城市后我再继续"),
        )
        assertFalse(StandaloneAgentHost.wasIrreversibleConfirmationExpired())
    }
}
