package com.obot.app.agent

import com.obot.app.executor.BlePointerPolicy
import com.obot.app.ui.ThemeMode

internal enum class AgentScopeMode {
    DAILY,
    DEV_TEST,
}

internal enum class ExecutionLimitMode {
    STEPS,
    TIME,
    BOTH,
}

/** 收音源路由：自动跟随外设能力 / 强制板载麦 / 强制手机麦。 */
internal enum class VoiceSourceMode {
    AUTO,
    PERIPHERAL,
    PHONE,
}

/** Local, on-device configuration. API keys are never kept in plain values here. */
internal data class AgentConfig(
    val vlmProfiles: List<VlmProfile> = emptyList(),
    val activeVlmProfileId: String? = null,
    val scopeMode: AgentScopeMode = AgentScopeMode.DAILY,
    val announceSteps: Boolean = false,
    val executionLimitMode: ExecutionLimitMode = ExecutionLimitMode.STEPS,
    val maxSteps: Int = DEFAULT_MAX_STEPS,
    val maxDurationSec: Int = DEFAULT_MAX_DURATION_SEC,
    val stuckThreshold: Int = DEFAULT_STUCK_THRESHOLD,
    val captureMaxShortSide: Int = DEFAULT_CAPTURE_SHORT_SIDE,
    val maxHistory: Int = DEFAULT_MAX_HISTORY,
    val historyMaxAgeDays: Int = DEFAULT_HISTORY_MAX_AGE_DAYS,
    val runtimeLogQuotaMb: Int = DEFAULT_RUNTIME_LOG_QUOTA_MB,
    val apiEnabled: Boolean = false,
    val apiPort: Int = DEFAULT_API_PORT,
    /** 蓝牙指针策略（t0198 起与加密快照同源，旧 SharedPreferences 一次性迁移）。 */
    val pointerPolicy: BlePointerPolicy = BlePointerPolicy.AUTO,
    /** 界面主题模式（t0198 起与加密快照同源，旧 SharedPreferences 一次性迁移）。 */
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val riskGuardEnabled: Boolean = true,
    /** 控机期屏幕常亮保活开关（t0151）：持久化，服务在线期间持有唤醒锁。 */
    val keepAwakeEnabled: Boolean = false,
    val voiceSourceMode: VoiceSourceMode = VoiceSourceMode.AUTO,
    val deviceId: String = "",
    val deviceName: String = "",
    /** 极简模式：新建安装默认开启；存量配置缺字段时解码为 false（见 AgentState.decode）。 */
    val minimalMode: Boolean = true,
) {
    fun isStandaloneReady(): Boolean = validationError() == null

    /** 当前激活模型；激活 ID 失效时回退到首个已保存模型。 */
    fun activeVlmProfile(): VlmProfile? =
        vlmProfiles.firstOrNull { it.id == activeVlmProfileId } ?: vlmProfiles.firstOrNull()

    fun upsertVlmProfile(profile: VlmProfile): AgentConfig {
        val replaced = vlmProfiles.any { it.id == profile.id }
        val next = if (replaced) {
            vlmProfiles.map { if (it.id == profile.id) profile else it }
        } else {
            vlmProfiles + profile
        }
        val nextActive = activeVlmProfileId?.takeIf { id -> next.any { it.id == id } }
            ?: next.firstOrNull()?.id
        return copy(vlmProfiles = next, activeVlmProfileId = nextActive)
    }

    fun activateVlmProfile(id: String): AgentConfig =
        if (vlmProfiles.any { it.id == id }) copy(activeVlmProfileId = id) else this

    fun removeVlmProfile(id: String): AgentConfig {
        val next = vlmProfiles.filterNot { it.id == id }
        val nextActive = when {
            next.isEmpty() -> null
            activeVlmProfileId == id || next.none { it.id == activeVlmProfileId } -> next.first().id
            else -> activeVlmProfileId
        }
        return copy(vlmProfiles = next, activeVlmProfileId = nextActive)
    }

    fun vlmValidationError(): String? {
        if (vlmProfiles.isEmpty()) return "尚未添加多模态大模型配置"
        val profile = activeVlmProfile() ?: return "尚未添加多模态大模型配置"
        return profile.validationError()
    }

    fun validationError(): String? = vlmValidationError() ?: settingsValidationError()

    fun settingsValidationError(): String? = when {
        maxSteps !in 1..MAX_STEPS_LIMIT -> "步数上限需在 1..$MAX_STEPS_LIMIT"
        maxDurationSec !in MIN_DURATION_SEC..MAX_DURATION_SEC ->
            "时间上限需在 ${MIN_DURATION_SEC / 60}..${MAX_DURATION_SEC / 60} 分钟（${MIN_DURATION_SEC}..${MAX_DURATION_SEC} 秒）"
        stuckThreshold !in 1..maxSteps -> "无变化阈值需在 1..$maxSteps"
        captureMaxShortSide !in MIN_CAPTURE_SHORT_SIDE..MAX_CAPTURE_SHORT_SIDE ->
            "模型截图短边上限需在 $MIN_CAPTURE_SHORT_SIDE..$MAX_CAPTURE_SHORT_SIDE 像素"
        maxHistory < 1 -> "历史条数上限须为正数"
        historyMaxAgeDays < 1 -> "清理天数须为正数"
        runtimeLogQuotaMb !in MIN_RUNTIME_LOG_QUOTA_MB..MAX_RUNTIME_LOG_QUOTA_MB ->
            "运行日志容量上限需在 $MIN_RUNTIME_LOG_QUOTA_MB..$MAX_RUNTIME_LOG_QUOTA_MB MB"
        apiPort !in MIN_API_PORT..MAX_API_PORT -> "开放 API 端口需在 $MIN_API_PORT..$MAX_API_PORT"
        deviceName.length > MAX_DEVICE_NAME_CHARS -> "设备名称不得超过 $MAX_DEVICE_NAME_CHARS 个字符"
        else -> null
    }

    fun withDeviceName(name: String): AgentConfig = copy(
        deviceName = name.trim(),
    )

    companion object {
        const val DEFAULT_MAX_STEPS = 256
        const val DEFAULT_MAX_DURATION_SEC = 300
        const val MIN_DURATION_SEC = 30
        const val MAX_DURATION_SEC = 10_800
        const val DEFAULT_STUCK_THRESHOLD = 3
        const val DEFAULT_CAPTURE_SHORT_SIDE = 720
        const val MIN_CAPTURE_SHORT_SIDE = 480
        const val MAX_CAPTURE_SHORT_SIDE = 1080
        const val DEFAULT_MAX_HISTORY = 50
        const val DEFAULT_HISTORY_MAX_AGE_DAYS = 30
        const val MAX_STEPS_LIMIT = 1024
        const val DEFAULT_RUNTIME_LOG_QUOTA_MB = 100
        const val MIN_RUNTIME_LOG_QUOTA_MB = 10
        const val MAX_RUNTIME_LOG_QUOTA_MB = 1000
        const val DEFAULT_API_PORT = 8765
        const val MIN_API_PORT = 1024
        const val MAX_API_PORT = 65535
        const val MAX_DEVICE_NAME_CHARS = 32

        internal fun endpoint(baseUrl: String, path: String): String {
            val trimmed = baseUrl.trim().trimEnd('/')
            if (trimmed.isEmpty()) return ""
            return if (trimmed.endsWith("/v1")) "$trimmed${path.removePrefix("/v1")}" else "$trimmed$path"
        }
    }
}

internal data class TaskRecord(
    val id: String,
    val goal: String,
    val status: String,
    val reply: String = "",
    val steps: Int = 0,
    val createdAtMs: Long,
    val notes: List<String> = emptyList(),
    val noteProgress: String? = null,
    val source: String = SOURCE_TYPED,
    val wakeWord: String = "",
    val blockedReason: String = "",
    val handoffKind: RiskHandoffKind? = null,
) {
    var noteEntries: List<NotebookEntry> = emptyList()
        internal set

    fun withNoteEntries(entries: List<NotebookEntry>): TaskRecord = also {
        it.noteEntries = entries
    }

    companion object {
        const val SOURCE_TYPED = "typed"
        const val SOURCE_VOICE = "voice"
    }
}

/** Pure retention logic shared by the Android store and its JVM tests. */
internal object HistoryPruner {
    fun prune(
        records: List<TaskRecord>,
        nowMs: Long,
        maxAgeMs: Long,
        maxCount: Int,
    ): List<TaskRecord> = records
        .filter { nowMs - it.createdAtMs <= maxAgeMs }
        .sortedByDescending { it.createdAtMs }
        .take(maxCount)
}
