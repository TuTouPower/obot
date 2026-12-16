package com.obot.app.agent

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.random.Random
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal data class VlmProbeColor(
    val name: String,
    val english: String,
    val red: Int,
    val green: Int,
    val blue: Int,
) {
    companion object {
        val RED = VlmProbeColor("红", "red", 220, 30, 30)
        val BLUE = VlmProbeColor("蓝", "blue", 20, 60, 220)
        val GREEN = VlmProbeColor("绿", "green", 20, 180, 60)
        val YELLOW = VlmProbeColor("黄", "yellow", 245, 220, 20)
        val BLACK = VlmProbeColor("黑", "black", 10, 10, 10)
        val WHITE = VlmProbeColor("白", "white", 250, 250, 250)
        val ORANGE = VlmProbeColor("橙", "orange", 250, 140, 20)
        val PURPLE = VlmProbeColor("紫", "purple", 130, 30, 180)

        /** 高对比、互异色对；每次随机挑选一对并随机交换左右。 */
        val HIGH_CONTRAST_PAIRS: List<Pair<VlmProbeColor, VlmProbeColor>> = listOf(
            RED to BLUE,
            GREEN to YELLOW,
            BLACK to WHITE,
            ORANGE to PURPLE,
            RED to GREEN,
            BLUE to YELLOW,
            BLACK to ORANGE,
            WHITE to PURPLE,
            RED to WHITE,
            BLUE to BLACK,
            GREEN to PURPLE,
            YELLOW to BLACK,
        )

        val PALETTE: List<VlmProbeColor> = HIGH_CONTRAST_PAIRS.flatMap { listOf(it.first, it.second) }.distinctBy { it.name }
    }
}

/** 动态视觉真值挑战：左右两块纯色，模型必须准确说出当次随机颜色。 */
internal data class VlmProbeChallenge(
    val leftColor: VlmProbeColor,
    val rightColor: VlmProbeColor,
) {
    fun imageDataUri(): String = "data:image/png;base64," + Base64.getEncoder().encodeToString(pngBytes())

    fun matches(reply: String): Boolean {
        val compact = reply.lowercase().replace(Regex("[\\s，。,.、；;：:（）()【】\\[\\]\"'`]"), "")
        val leftMarkers = listOf("左", "left")
        val rightMarkers = listOf("右", "right")
        return sideMatches(compact, leftMarkers, rightMarkers, leftColor) &&
            sideMatches(compact, rightMarkers, leftMarkers, rightColor)
    }

    /** 同时支持「左红，右蓝」「红色在左，蓝色在右」与英文 left/right 表达，拒绝左右错配。 */
    private fun sideMatches(
        compact: String,
        markers: List<String>,
        otherMarkers: List<String>,
        color: VlmProbeColor,
    ): Boolean {
        val index = markers.mapNotNull { marker -> compact.indexOf(marker).takeIf { it >= 0 } }.minOrNull()
            ?: return false
        val nextOther = otherMarkers.mapNotNull { marker -> compact.indexOf(marker).takeIf { it > index } }.minOrNull()
            ?: compact.length
        val previousOther = otherMarkers.mapNotNull { marker -> compact.indexOf(marker).takeIf { it in 0 until index } }.maxOrNull()
            ?: 0
        val before = compact.substring(previousOther, index)
        val after = compact.substring(index, nextOther)
        return before.contains(color.name) || before.contains(color.english) ||
            after.contains(color.name) || after.contains(color.english)
    }

    fun prompt(): String =
        "这是一张左右两块纯色拼接的测试图片。请只回答左半部分和右半部分的颜色，格式必须为「左X，右Y」（X、Y 为颜色名）。" +
            "如果你看不到图片或图片被替换，请只回答「无图」。不要解释。"

    private fun pngBytes(): ByteArray {
        val width = IMAGE_WIDTH
        val height = IMAGE_HEIGHT
        val stride = 1 + width * 3
        val raw = ByteArray(stride * height)
        for (y in 0 until height) {
            val rowStart = y * stride
            raw[rowStart] = 0
            for (x in 0 until width) {
                val color = if (x < width / 2) leftColor else rightColor
                val pixel = rowStart + 1 + x * 3
                raw[pixel] = color.red.toByte()
                raw[pixel + 1] = color.green.toByte()
                raw[pixel + 2] = color.blue.toByte()
            }
        }
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val header = ByteArray(13)
        putInt(header, 0, width)
        putInt(header, 4, height)
        header[8] = 8
        header[9] = 2
        header[10] = 0
        header[11] = 0
        header[12] = 0
        writeChunk(out, "IHDR", header)
        writeChunk(out, "IDAT", deflate(raw))
        writeChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun deflate(raw: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_SPEED)
        try {
            deflater.setInput(raw)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (!deflater.finished()) {
                val written = deflater.deflate(buffer)
                out.write(buffer, 0, written)
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun writeChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val length = ByteArray(4).also { putInt(it, 0, data.size) }
        out.write(length)
        out.write(typeBytes)
        out.write(data)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(data)
        val crcBytes = ByteArray(4).also { putInt(it, 0, crc.value.toInt()) }
        out.write(crcBytes)
    }

    private fun putInt(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
    }

    companion object {
        private const val IMAGE_WIDTH = 320
        private const val IMAGE_HEIGHT = 160

        fun random(random: Random = Random.Default): VlmProbeChallenge {
            val pair = VlmProbeColor.HIGH_CONTRAST_PAIRS[random.nextInt(VlmProbeColor.HIGH_CONTRAST_PAIRS.size)]
            val swap = random.nextBoolean()
            return if (swap) {
                VlmProbeChallenge(pair.second, pair.first)
            } else {
                VlmProbeChallenge(pair.first, pair.second)
            }
        }
    }
}

internal enum class VlmProbeStatus {
    PASSED,
    AUTH_FAILED,
    NETWORK_FAILED,
    NON_MULTIMODAL,
    HTTP_FAILED,
    INVALID_RESPONSE,
    CANCELLED,
}

internal data class VlmProbeOutcome(
    val status: VlmProbeStatus,
    val message: String,
) {
    val passed: Boolean get() = status == VlmProbeStatus.PASSED
}

/** 可注入的探测器接口，供设置页单测与真机共用同一判定语义。 */
internal interface VlmMultimodalTester {
    fun probe(profile: VlmProfile): VlmProbeOutcome

    /** 带在途 Call 注册的探测：调用方可在离开页面/关闭编辑器时主动取消在途请求。 */
    fun probe(profile: VlmProfile, registerCall: (okhttp3.Call) -> Unit): VlmProbeOutcome = probe(profile)

    /**
     * 带用户取消信号的探测。[isUserCancelled] 为真时在途失败归类为取消，
     * 与 OkHttp 自身超时内部标记的 canceled 状态严格区分。
     */
    fun probe(
        profile: VlmProfile,
        registerCall: (okhttp3.Call) -> Unit,
        isUserCancelled: () -> Boolean,
    ): VlmProbeOutcome = probe(profile, registerCall)
}

/**
 * 动态视觉真值多模态探测器：仅当模型准确识别当次随机左右颜色才判通过。
 * 可拦截 HTTP 400/422 的纯文本模型，也能识别 HTTP 200 但静默吞图的伪多模态响应。
 */
internal class VlmMultimodalProbe(
    private val client: OkHttpClient = defaultProbeClient(),
    private val sessionId: String = VlmRequestHeaders.newSessionId(),
    private val random: Random = Random.Default,
) : VlmMultimodalTester {
    override fun probe(profile: VlmProfile): VlmProbeOutcome = probe(profile) {}

    override fun probe(profile: VlmProfile, registerCall: (okhttp3.Call) -> Unit): VlmProbeOutcome =
        probe(profile, registerCall) { false }

    override fun probe(
        profile: VlmProfile,
        registerCall: (okhttp3.Call) -> Unit,
        isUserCancelled: () -> Boolean,
    ): VlmProbeOutcome {
        profile.validationError()?.let {
            return VlmProbeOutcome(VlmProbeStatus.INVALID_RESPONSE, it)
        }
        val challenge = VlmProbeChallenge.random(random)
        val body = buildBody(profile, challenge)
        val request = try {
            VlmRequestHeaders.apply(
                Request.Builder()
                    .url(profile.endpoint())
                    .header("Authorization", "Bearer ${profile.apiKey}"),
                sessionId,
                includeSession = profile.isOpenCodeGo(),
            ).post(body.toRequestBody(JSON)).build()
        } catch (_: IllegalArgumentException) {
            return VlmProbeOutcome(
                VlmProbeStatus.INVALID_RESPONSE,
                "接口地址格式无效：请检查 Base URL 是否包含空格、非法端口或缺失主机名",
            )
        }
        val call = client.newCall(request)
        registerCall(call)
        return try {
            call.execute().use { response ->
                val raw = response.body?.string().orEmpty()
                when {
                    response.code == 401 || response.code == 403 -> VlmProbeOutcome(
                        VlmProbeStatus.AUTH_FAILED,
                        "鉴权失败（HTTP ${response.code}）：API Key 无效或没有访问该模型的权限",
                    )
                    response.code in IMAGE_REJECTED_CODES -> nonMultimodal(
                        "接口拒绝图片输入（HTTP ${response.code}），该模型不支持多模态图片输入",
                    )
                    !response.isSuccessful -> VlmProbeOutcome(
                        VlmProbeStatus.HTTP_FAILED,
                        "接口返回异常（HTTP ${response.code}）：${sanitize(raw)}",
                    )
                    else -> evaluateContent(raw, challenge)
                }
            }
        } catch (error: IOException) {
            when {
                isUserCancelled() -> VlmProbeOutcome(VlmProbeStatus.CANCELLED, "探测已取消")
                error is SocketTimeoutException -> VlmProbeOutcome(
                    VlmProbeStatus.NETWORK_FAILED,
                    "请求超时：网络不稳定或接口响应过慢，请稍后重试",
                )
                else -> VlmProbeOutcome(
                    VlmProbeStatus.NETWORK_FAILED,
                    "网络不可达：无法连接接口地址，请检查网络与 Base URL",
                )
            }
        }
    }

    private fun buildBody(profile: VlmProfile, challenge: VlmProbeChallenge): String {
        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text", challenge.prompt()))
            .put(
                JSONObject().put("type", "image_url").put(
                    "image_url",
                    JSONObject().put("url", challenge.imageDataUri()),
                ),
            )
        val body = JSONObject()
            .put("model", profile.model)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", "你是严谨的视觉能力检测器，只按用户要求作答。"))
                    .put(JSONObject().put("role", "user").put("content", content)),
            )
            .put("temperature", 0)
            .put("max_tokens", MAX_TOKENS)
        profile.reasoningEffort()?.let { body.put("reasoning_effort", it) }
        return body.toString()
    }

    private fun evaluateContent(raw: String, challenge: VlmProbeChallenge): VlmProbeOutcome {
        val content = try {
            val choices = JSONObject(raw).optJSONArray("choices")
            if (choices == null || choices.length() == 0) {
                return VlmProbeOutcome(VlmProbeStatus.INVALID_RESPONSE, "接口未返回有效消息（缺少 choices）")
            }
            val message = choices.getJSONObject(0).optJSONObject("message")
                ?: return VlmProbeOutcome(VlmProbeStatus.INVALID_RESPONSE, "接口未返回有效消息（缺少 message）")
            val value = message.opt("content")
            when (value) {
                is String -> value
                null, JSONObject.NULL -> ""
                else -> value.toString()
            }
        } catch (_: Exception) {
            return VlmProbeOutcome(VlmProbeStatus.INVALID_RESPONSE, "接口返回内容无法解析（HTTP 200）")
        }
        if (content.isBlank()) {
            return nonMultimodal("模型没有返回图片识别结果")
        }
        if (challenge.matches(content)) {
            return VlmProbeOutcome(
                VlmProbeStatus.PASSED,
                "连接成功，已确认真实看图能力（左${challenge.leftColor.name}，右${challenge.rightColor.name}）",
            )
        }
        return nonMultimodal("模型未识别出当次随机测试图（回复：${sanitize(content)}）")
    }

    private fun nonMultimodal(detail: String): VlmProbeOutcome = VlmProbeOutcome(
        VlmProbeStatus.NON_MULTIMODAL,
        "该模型不支持图片输入（非多模态模型），欧宝强制要求使用多模态视觉大模型。$detail",
    )

    private fun sanitize(raw: String): String = raw
        .replace(Regex("(?i)(sk-[A-Za-z0-9_-]+|oc_sk_[A-Za-z0-9_-]+|bearer\\s+[A-Za-z0-9._-]+)"), "<已脱敏>")
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(120)

    companion object {
        const val MAX_TOKENS = 1024

        private val IMAGE_REJECTED_CODES = setOf(400, 415, 422)
        private val JSON = "application/json; charset=utf-8".toMediaType()

        fun defaultProbeClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
    }
}
