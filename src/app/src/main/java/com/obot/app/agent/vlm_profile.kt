package com.obot.app.agent

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** 面向普通用户公开的接口预设；密钥始终由用户输入，不内置。 */
internal enum class VlmTemplate(
    val label: String,
    val defaultBaseUrl: String,
    val defaultModel: String = "",
) {
    DEEPSEEK_OFFICIAL("DeepSeek 官方接口", "https://api.deepseek.com/v1", "deepseek-chat"),
    CUSTOM_OPENAI_COMPATIBLE("自定义 OpenAI 兼容接口", ""),
    OPENCODE_GO("OpenCode Go 接口", "https://opencode.ai/inference/go/openai/v1", "hy4-flash"),
}

/** 一条已保存的多模态视觉大模型配置。 */
internal data class VlmProfile(
    val id: String,
    val displayName: String,
    val template: VlmTemplate,
    val baseUrl: String,
    val apiKey: String,
    val model: String,
) {
    fun validationError(): String? = when {
        displayName.isBlank() -> "请填写模型显示名称"
        baseUrl.isBlank() -> "请填写接口地址"
        !isHttpUrl(baseUrl) -> "接口地址须以 http:// 或 https:// 开头"
        baseUrl.trim().toHttpUrlOrNull() == null -> "接口地址格式无效：请检查空格、端口或主机名"
        apiKey.isBlank() -> "请填写 API Key"
        model.isBlank() -> "请填写模型名"
        else -> null
    }

    fun endpoint(): String = AgentConfig.endpoint(baseUrl, "/v1/chat/completions")

    /** OpenCode Go 预设或已把官方 Go 网关地址填为自定义接口，都按 Go 契约发请求。 */
    fun isOpenCodeGo(): Boolean {
        if (template == VlmTemplate.OPENCODE_GO) return true
        val url = baseUrl.trim().toHttpUrlOrNull() ?: return false
        val segments = url.pathSegments
        return url.host == "opencode.ai" &&
            segments.size >= 2 && segments[0] == "inference" && segments[1] == "go"
    }

    fun providerLabel(): String =
        if (isOpenCodeGo()) VlmTemplate.OPENCODE_GO.label else template.label

    /** 仅 Go 的 hy4-flash 支持关闭思考；其余模型保持上游默认。 */
    fun reasoningEffort(): String? =
        if (isOpenCodeGo() && model.trim().equals("hy4-flash", ignoreCase = true)) {
            "no_think"
        } else {
            null
        }

    private fun isHttpUrl(raw: String): Boolean {
        val trimmed = raw.trim().lowercase()
        return trimmed.startsWith("http://") || trimmed.startsWith("https://")
    }
}

/** 统一的请求头契约：规范应用标识 + 对同一会话稳定的会话号。 */
internal object VlmRequestHeaders {
    const val USER_AGENT = "ObotAgent/0.3.4 (Android; Obot-Multimodal-Agent)"
    const val SESSION_HEADER = "x-opencode-session"

    fun newSessionId(): String = java.util.UUID.randomUUID().toString()

    fun apply(
        builder: okhttp3.Request.Builder,
        sessionId: String,
        includeSession: Boolean,
    ): okhttp3.Request.Builder {
        val withAgent = builder.header("User-Agent", USER_AGENT)
        return if (includeSession) withAgent.header(SESSION_HEADER, sessionId) else withAgent
    }
}
