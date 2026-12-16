package com.obot.app.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LocalAgentConfigTest {
    @Test
    fun `endpoint appends v1 path once`() {
        assertEquals("https://api.example.com/v1/chat/completions", AgentConfig.endpoint("https://api.example.com/", "/v1/chat/completions"))
        assertEquals("https://api.example.com/v1/chat/completions", AgentConfig.endpoint("https://api.example.com/v1", "/v1/chat/completions"))
    }

    // 原 `validation requires model config and bounds` 断言旧规格 DEFAULT_MAX_STEPS=8 与步数上限 1..30；
    // 端侧 Mobile-Use Harness 规格升级为默认 256 步（上限 1024）并支持按时间/双上限策略，故整体替换为新规格校验测试。
    @Test
    fun `validation enforces 256-step default, step and duration bounds, and state round-trip`() {
        val base = testAgentConfig(vlmBaseUrl = "https://api.example.com", vlmApiKey = "k", vlmModel = "m")
        assertEquals(256, base.maxSteps)
        assertEquals(ExecutionLimitMode.STEPS, base.executionLimitMode)
        assertEquals(300, base.maxDurationSec)
        assertEquals(null, base.validationError())
        assertEquals("请填写 API Key", base.copy(
            vlmProfiles = listOf(base.activeVlmProfile()!!.copy(apiKey = "")),
        ).validationError())
        assertEquals("步数上限需在 1..1024", base.copy(maxSteps = 0).validationError())
        assertEquals("步数上限需在 1..1024", base.copy(maxSteps = 1025).validationError())
        assertTrue(base.copy(maxDurationSec = 10).validationError()?.contains("时间上限") == true)
        assertEquals("无变化阈值需在 1..256", base.copy(stuckThreshold = 257).validationError())
        assertEquals(AgentConfig.DEFAULT_CAPTURE_SHORT_SIDE, base.captureMaxShortSide)
        assertEquals(null, base.copy(captureMaxShortSide = 480).validationError())
        assertEquals(null, base.copy(captureMaxShortSide = 1080).validationError())
        assertTrue(base.copy(captureMaxShortSide = 479).validationError() != null)
        assertTrue(base.copy(captureMaxShortSide = 1081).validationError() != null)

        val timeState = AgentState(
            config = base.copy(
                executionLimitMode = ExecutionLimitMode.BOTH,
                maxSteps = 256,
                maxDurationSec = 600,
            )
        )
        val decoded = AgentState.decode(timeState.encode())
        assertEquals(ExecutionLimitMode.BOTH, decoded.config.executionLimitMode)
        assertEquals(256, decoded.config.maxSteps)
        assertEquals(600, decoded.config.maxDurationSec)

        // 收音源路由随加密快照与口令备份一起往返，旧状态缺省自动跟随
        assertEquals(VoiceSourceMode.AUTO, decoded.config.voiceSourceMode)
        val phoneState = AgentState(config = base.copy(voiceSourceMode = VoiceSourceMode.PHONE))
        assertEquals(
            VoiceSourceMode.PHONE,
            AgentState.decode(phoneState.encode()).config.voiceSourceMode,
        )
    }

    @Test
    fun `minimalMode defaults on for fresh config and off for legacy state`() {
        assertTrue(AgentConfig().minimalMode)
        val base = testAgentConfig(vlmBaseUrl = "https://api.example.com", vlmApiKey = "k", vlmModel = "m")
        val onState = AgentState(config = base.copy(minimalMode = true))
        assertTrue(AgentState.decode(onState.encode()).config.minimalMode)
        val offState = AgentState(config = base.copy(minimalMode = false))
        assertFalse(AgentState.decode(offState.encode()).config.minimalMode)
        val legacyRoot = JSONObject(onState.encode()).apply { getJSONObject("config").remove("minimal_mode") }
        assertFalse(AgentState.decode(legacyRoot.toString()).config.minimalMode)
    }

    @Test
    fun `history pruner drops expired and keeps newest within count`() {
        val now = 10_000L
        val records = listOf(
            TaskRecord("old", "old", "finished", createdAtMs = now - 10_001L),
            TaskRecord("a", "a", "finished", createdAtMs = now - 100L),
            TaskRecord("b", "b", "finished", createdAtMs = now - 50L),
            TaskRecord("future", "f", "finished", createdAtMs = now + 100L),
        )
        val kept = HistoryPruner.prune(records, now, maxAgeMs = 10_000L, maxCount = 2)
        assertEquals(listOf("future", "b"), kept.map { it.id })
    }

}
