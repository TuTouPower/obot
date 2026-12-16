package com.obot.app.agent

/** 测试夹具：把旧单模型三元组便捷转成新的多模型配置，不进入生产代码。 */
internal fun testAgentConfig(
    vlmBaseUrl: String = "https://vlm.example.com",
    vlmApiKey: String = "test-key",
    vlmModel: String = "vlm-1",
    scopeMode: AgentScopeMode = AgentScopeMode.DAILY,
    announceSteps: Boolean = false,
    executionLimitMode: ExecutionLimitMode = ExecutionLimitMode.STEPS,
    maxSteps: Int = AgentConfig.DEFAULT_MAX_STEPS,
    maxDurationSec: Int = AgentConfig.DEFAULT_MAX_DURATION_SEC,
    stuckThreshold: Int = AgentConfig.DEFAULT_STUCK_THRESHOLD,
    captureMaxShortSide: Int = AgentConfig.DEFAULT_CAPTURE_SHORT_SIDE,
    maxHistory: Int = AgentConfig.DEFAULT_MAX_HISTORY,
    historyMaxAgeDays: Int = AgentConfig.DEFAULT_HISTORY_MAX_AGE_DAYS,
    runtimeLogQuotaMb: Int = AgentConfig.DEFAULT_RUNTIME_LOG_QUOTA_MB,
    minimalMode: Boolean = false,
): AgentConfig = AgentConfig(
    scopeMode = scopeMode,
    announceSteps = announceSteps,
    executionLimitMode = executionLimitMode,
    maxSteps = maxSteps,
    maxDurationSec = maxDurationSec,
    stuckThreshold = stuckThreshold,
    captureMaxShortSide = captureMaxShortSide,
    maxHistory = maxHistory,
    historyMaxAgeDays = historyMaxAgeDays,
    runtimeLogQuotaMb = runtimeLogQuotaMb,
    minimalMode = minimalMode,
).withVlm(vlmBaseUrl, vlmApiKey, vlmModel)

internal fun AgentConfig.withVlm(
    baseUrl: String = "https://vlm.example.com",
    apiKey: String = "test-key",
    model: String = "vlm-1",
): AgentConfig = upsertVlmProfile(
    VlmProfile(
        id = "test-profile-$model",
        displayName = model,
        template = VlmTemplate.CUSTOM_OPENAI_COMPATIBLE,
        baseUrl = baseUrl,
        apiKey = apiKey,
        model = model,
    ),
)
