package com.obot.app.agent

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
class RuntimeLogQuotaConfigTest {
    @Test
    fun `quota defaults to 100 MB and accepts 10 and 1000 MB bounds`() {
        assertEquals(100, AgentConfig().runtimeLogQuotaMb)
        assertEquals(1_000, AgentConfig.MAX_RUNTIME_LOG_QUOTA_MB)
        assertEquals(10, AgentConfig.MIN_RUNTIME_LOG_QUOTA_MB)
        assertNull(testAgentConfig(runtimeLogQuotaMb = 10).validationError())
        assertNull(testAgentConfig(runtimeLogQuotaMb = 1000).validationError())
    }

    @Test
    fun `quota below 10 or above 1000 is rejected with an explicit message`() {
        assertEquals(
            "运行日志容量上限需在 10..1000 MB",
            testAgentConfig(runtimeLogQuotaMb = 9).validationError(),
        )
        assertEquals(
            "运行日志容量上限需在 10..1000 MB",
            testAgentConfig(runtimeLogQuotaMb = 1001).validationError(),
        )
    }

    @Test
    fun `encrypted snapshot round trips the quota`() {
        val state = AgentState(config = testAgentConfig(runtimeLogQuotaMb = 250))
        val decoded = AgentState.decode(state.encode())
        assertEquals(250, decoded.config.runtimeLogQuotaMb)
    }

    @Test
    fun `passphrase backup round trips the quota and excludes runtime log bodies`() {
        val store = LocalAgentStore(
            org.robolectric.RuntimeEnvironment.getApplication(),
            InMemorySecretStore(),
        )
        store.saveConfig(testAgentConfig(runtimeLogQuotaMb = 320))
        val logs = StandaloneAgentHost.runtimeLogStore(
            org.robolectric.RuntimeEnvironment.getApplication(),
            store,
        )
        val taskId = logs.beginTask("SENSITIVE-LOG-MARKER", "m", "u", 1_000L, taskId = "backup-task")
        logs.appendStep(
            taskId,
            1,
            AgentFrame(1, "", "d", 1_100L),
            ObservationView(foregroundPackage = "com.MobileTicket"),
            Decision(frameSeq = 1),
            null,
            emptySet(),
            1_200L,
        )
        logs.awaitIdle()
        val passphrase = "runtime-log-passphrase".toCharArray()
        try {
            val backup = store.exportBackup(passphrase)
            store.verifyBackup(backup, passphrase)
            val opened = AgentState.decode(AgentBackup.open(backup, passphrase))
            assertEquals(320, opened.config.runtimeLogQuotaMb)
            assertTrue(opened.records.isEmpty())
            assertFalse("备份解码后的状态不得包含运行日志正文", opened.encode().contains("SENSITIVE-LOG-MARKER"))
            assertTrue(logs.listTasks().any { it.taskId == "backup-task" })
        } finally {
            passphrase.fill('\u0000')
            logs.clearAll()
        }
    }
}
