package com.obot.app.api

import com.obot.app.agent.AgentAction
import com.obot.app.agent.ActionErrorCode

/** 二进制直出截图结果：成功只携带 JPEG 字节，任何错误分支都不携带图像正文。 */
internal sealed class ApiScreenshot {
    data class Jpeg(val bytes: ByteArray, val width: Int, val height: Int) : ApiScreenshot()
    object Locked : ApiScreenshot()
    object SecureFrame : ApiScreenshot()
    data class Failed(val reason: String) : ApiScreenshot()
}

/** `POST /v1/actions/tap_element` 的目标解析结果。 */
internal sealed class ApiElementResolution {
    data class Resolved(
        val action: AgentAction.Tap,
        val ref: String?,
        val label: String?,
        val matchedBy: String,
        val observedSignature: String? = null,
    ) : ApiElementResolution()

    data class Ambiguous(val target: String, val candidates: List<String>) : ApiElementResolution()

    data class NotFound(
        val target: String,
        val hint: String,
        val candidates: List<String> = emptyList(),
    ) : ApiElementResolution()

    /** 旧 `@编号` 指向的窗口内容已变化：拒绝执行，要求调用方重新观测。 */
    data class Stale(val target: String) : ApiElementResolution()
}

/** `POST /v1/actions/open_url` 结果：回读实际前台包名。 */
internal data class ApiOpenUrlResult(
    val ok: Boolean,
    val allowed: Boolean = true,
    val foregroundPackage: String = "",
    val reason: String = "",
    val errorCode: ActionErrorCode? = null,
)

/** 一次语音识别的终态：`final` 与 `timedOut` 互斥，供有界监听端点回执。 */
internal data class ApiVoiceTranscript(
    val text: String = "",
    val final: Boolean = false,
    val timedOut: Boolean = false,
    val atMs: Long? = null,
)

/** 有界语音监听结果：成功/真超时、并发占用与启动失败严格区分，不再伪装成 200 超时。 */
internal sealed interface ApiVoiceListenResult {
    data class Completed(val transcript: ApiVoiceTranscript) : ApiVoiceListenResult
    data object Busy : ApiVoiceListenResult
    data object StartFailed : ApiVoiceListenResult
}

/** 剪贴板读取结果：严格区分获焦读取（含确认为空/非纯文本）与忙碌、锁屏、超时、系统不可用。 */
internal sealed interface ApiClipboardReadResult {
    /** 已在窗口焦点内完成读取；`text = null` 表示剪贴板确实为空或非纯文本。 */
    data class Read(val text: String?) : ApiClipboardReadResult
    data object Busy : ApiClipboardReadResult
    data object Locked : ApiClipboardReadResult
    data object TimedOut : ApiClipboardReadResult
    data class Unavailable(val reason: String) : ApiClipboardReadResult
}

/** 口令备份导入结果：`Rejected` 表示口令错误或载荷损坏，现状零损坏。 */
internal enum class ApiBackupImportResult {
    OK,
    REJECTED,
}

/** 开放 API 新增能力面的统一数值与字符上界（AC 与类型化错误共用）。 */
internal object ApiLimits {
    const val MIN_MAX_SHORT_SIDE = 480
    const val MAX_MAX_SHORT_SIDE = 1080
    const val MIN_JPEG_QUALITY = 40
    const val MAX_JPEG_QUALITY = 95
    const val DEFAULT_JPEG_QUALITY = 78

    const val MIN_WAIT_MS = 100
    const val MAX_WAIT_MS = 15_000

    const val MAX_QUERY_CHARS = 64
    const val MAX_CLIPBOARD_CHARS = 100_000
    const val MAX_URI_CHARS = 2_048
    const val MAX_TARGET_CHARS = 128
    const val MAX_SIGNATURE_CHARS = 8_192

    const val DEFAULT_AUDIT_LIMIT = 50
    const val MIN_AUDIT_LIMIT = 1
    const val MAX_AUDIT_LIMIT = 500

    const val MIN_VOICE_LISTEN_TIMEOUT_MS = 1_000
    const val MAX_VOICE_LISTEN_TIMEOUT_MS = 15_000
    const val DEFAULT_VOICE_LISTEN_TIMEOUT_MS = 8_000

    const val MAX_BACKUP_BODY_BYTES = 16 * 1024 * 1024 + 64 * 1024
}

/** 加密键值偏好上界（`review_20261209_231201` A13）。 */
internal object ApiMemoryPolicy {
    const val MAX_KEY_CHARS = 64
    const val MAX_VALUE_CHARS = 4_096
    const val MAX_ENTRIES = 256

    fun keyError(key: String): String? = when {
        key.isEmpty() -> "key 不能为空"
        key.length > MAX_KEY_CHARS -> "key 长度需在 1..$MAX_KEY_CHARS"
        key.any { it.code < 0x20 } -> "key 不支持控制字符"
        else -> null
    }

    fun putError(key: String, value: String): String? = when {
        keyError(key) != null -> keyError(key)
        value.length > MAX_VALUE_CHARS -> "value 长度需不超过 $MAX_VALUE_CHARS"
        else -> null
    }
}

/** 设置枚举字段的线上取值。 */
internal object ApiSettingsValues {
    val POINTER_POLICIES = setOf("auto", "ble_abs", "ble_rel")
    val THEME_MODES = setOf("system", "light", "dark")
}

/** 可启动应用结构化列表的作用域过滤（`DEV_TEST` 只放行测试靶场与许可系统界面）。 */
internal object ApiApps {
    fun byScope(
        apps: List<Pair<String, String>>,
        isAllowed: (String) -> Boolean,
    ): List<Pair<String, String>> = apps.filter { (pkg, _) -> isAllowed(pkg) }
}

/** 查询参数整数解析：缺省取默认值，非法或越界抛出可被控制层转成 400 的参数错误。 */
internal object ApiQuery {
    fun int(
        query: Map<String, String>,
        key: String,
        default: Int,
        range: IntRange,
        onInvalid: (String) -> Nothing,
    ): Int {
        val raw = query[key] ?: return default
        val parsed = raw.trim().toIntOrNull()
        if (parsed == null || parsed !in range) {
            onInvalid("$key 需为 ${range.first}..${range.last} 的整数")
        }
        return parsed
    }
}
