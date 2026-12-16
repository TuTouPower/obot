package com.obot.app.agent

import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** OpenAI-compatible multimodal client; parsing and normalization live in VlmProtocol. */
internal class VlmClient(
    private val config: AgentConfig,
    private val client: OkHttpClient = defaultHttpClient(),
    private val stop: HardStopController? = null,
    private val sessionId: String = VlmRequestHeaders.newSessionId(),
) {
    fun decide(
        goal: String,
        frame: AgentFrame,
        observation: ObservationView,
        memory: List<String>,
        step: Int,
        frameSeq: Long,
        enabledTools: Set<HarnessTool> = HarnessTool.DEFAULT_ALL,
    ): Decision {
        if (frame.width <= 0 || frame.height <= 0) {
            return Decision(error = "invalid_frame_geometry")
        }
        val profile = config.activeVlmProfile() ?: return Decision(error = "vlm_config_missing")
        val body = VlmRequestBuilder.build(
            config, goal, AgentFrameView(frame.jpegBase64, frame.width, frame.height), observation, memory, step, frameSeq, enabledTools
        )
        val request = try {
            VlmRequestHeaders.apply(
                Request.Builder()
                    .url(profile.endpoint())
                    .header("Authorization", "Bearer ${profile.apiKey}"),
                sessionId,
                includeSession = profile.isOpenCodeGo(),
            )
                .post(body.toRequestBody(JSON))
                .build()
        } catch (_: IllegalArgumentException) {
            return Decision(error = "invalid_base_url")
        }
        val call = client.newCall(request)
        val cancel = { call.cancel() }
        stop?.register(cancel)
        return try {
            call.execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val error = if (isMultimodalRejection(response.code, raw)) {
                        ERROR_NON_MULTIMODAL
                    } else {
                        "http_${response.code}"
                    }
                    return Decision(error = error, rawResponse = raw)
                }
                ActionParser.parse(raw).let { decision ->
                    if (decision.rawResponse == null) decision.copy(rawResponse = raw) else decision
                }
            }
        } catch (_: IOException) {
            Decision(error = "transport")
        } finally {
            stop?.unregister(cancel)
        }
    }

    companion object {
        const val ERROR_NON_MULTIMODAL = "vlm_non_multimodal"
        const val NON_MULTIMODAL_MESSAGE =
            "该模型不支持图片输入（非多模态模型），欧宝强制要求使用多模态视觉大模型，请更换模型或接口"

        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val IMAGE_REJECTION_HINTS = listOf(
            "image_url",
            "image input",
            "image is not",
            "images are not",
            "vision",
            "multimodal",
            "multi-modal",
            "unsupported image",
            "does not support image",
            "not support image",
            "图片",
            "图像",
            "视觉",
            "多模态",
        )

        internal fun isMultimodalRejection(code: Int, body: String): Boolean {
            if (code !in setOf(400, 415, 422)) return false
            val normalized = body.lowercase()
            return IMAGE_REJECTION_HINTS.any { normalized.contains(it) }
        }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .callTimeout(95, TimeUnit.SECONDS)
            .build()
    }
}
