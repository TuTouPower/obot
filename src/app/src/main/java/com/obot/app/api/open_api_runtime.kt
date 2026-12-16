package com.obot.app.api

import com.obot.app.agent.AgentAction
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.ExecutionResult
import com.obot.app.agent.RuntimeLogReader
import com.obot.app.agent.VlmProbeOutcome
import com.obot.app.agent.VlmProfile
import org.json.JSONArray
import org.json.JSONObject

/** 端侧任务终态；id 由开放 API 层维护，与端侧运行日志任务 ID 分开。 */
internal data class ApiTaskResult(
    val status: String,
    val steps: Int = 0,
    val reply: String = "",
    val blockedReason: String = "",
    val notes: List<String> = emptyList(),
    val noteProgress: String? = null,
    val runtimeLogId: String? = null,
)

/**
 * 开放 API 与端侧能力的唯一接缝。生产实现由 StandaloneAgentHost 提供，
 * JVM 单测用内存替身验证鉴权、互斥与路由语义。
 */
internal interface OpenApiRuntime {
    fun isExecutionBusy(): Boolean

    /** 极简模式运行时开关（t0177）：开启时任务/语音等端侧自主路由回 501 不可用。 */
    fun minimalModeEnabled(): Boolean = false

    /** 同步抢占任务槽；返回 false 表示端侧已有本地任务或原子操作。 */
    fun startTask(goal: String, onFinished: (ApiTaskResult) -> Unit): Boolean

    /** 在 ask_user 追问态续跑；返回 false 表示端侧拒绝或不处于追问态。 */
    fun submitFollowUp(answer: String, onFinished: (ApiTaskResult) -> Unit): Boolean

    /** 不可逆确认是否已过期（过期时续跑拒绝须终态化任务记录，t0112 f0012）；默认无过期语义。 */
    fun wasIrreversibleConfirmationExpired(): Boolean = false

    fun stopAll(): Long

    fun observation(includeScreenshot: Boolean): JSONObject

    fun execute(action: AgentAction): ExecutionResult

    /** batch 步进执行：仅整批首步重置急停态，后续步透传停态以保证步间急停短路（t0151 f0001）。 */
    fun executeBatchStep(action: AgentAction, resetStop: Boolean): ExecutionResult = execute(action)

    fun peripheralJson(): JSONObject
    fun connectPeripheral(): Boolean
    fun disconnectPeripheral(): Boolean
    fun unpairPeripheral(): Boolean
    fun upgradePeripheralFirmware(): Boolean

    fun wakeWordsJson(): JSONObject
    fun selectWakeWord(wordId: String): Boolean
    fun speak(text: String): Boolean
    fun triggerListen(): Boolean

    fun historyJson(): JSONArray
    fun clearHistory()

    fun currentConfig(): AgentConfig
    fun saveConfig(config: AgentConfig): Boolean

    /**
     * 端点级字段读-改-写：在存储锁内基于最新快照执行 transform，只落盘 transform 结果，
     * 避免「锁外读快照 → 整份写回」回滚并发写入的其它字段。
     * 返回 null 表示 transform 拒绝写入（参数不合法）或落盘失败。
     */
    fun updateConfig(transform: (AgentConfig) -> AgentConfig?): AgentConfig?

    /** 持久设备身份：`device_id` / `device_name` 与版本身份。 */
    fun deviceJson(): JSONObject

    /** 二进制直出截图：只返回 JPEG 字节或类型化失败，绝不在错误分支携带图像正文。 */
    fun captureScreenshot(maxShortSide: Int, quality: Int): ApiScreenshot

    /** 可启动应用结构化列表；由实现按当前作用域模式追加 `DEV_TEST` 包名围栏。 */
    fun installedApps(query: String): List<Pair<String, String>>

    /** 与端侧体检同源的就绪状态。 */
    fun readinessJson(): JSONObject

    /** 最近审计记录（方法/路径/状态/来源/体积/耗时），不含请求体正文。 */
    fun auditEntries(limit: Int): JSONArray

    /**
     * 按当屏最新结构树解析点击目标；`signature` 为观测接口回传的内容签名，
     * 缺失时对 `@编号` 采用最近一次观测签名，页面已变化则返回 `Stale`。
     */
    fun resolveElement(target: String, signature: String?): ApiElementResolution

    fun executeElement(element: ApiElementResolution.Resolved): ExecutionResult = execute(element.action)

    /** 打开深链并按当屏回读前台包名；作用域围栏由实现执行。 */
    fun openUrl(uri: String): ApiOpenUrlResult

    /** batch 步间打开深链：透传 resetStop=false 以保留步间急停态（t0151 f0011）。 */
    fun openUrlForBatch(uri: String, resetStop: Boolean): ApiOpenUrlResult = openUrl(uri)

    fun clipboardRead(): ApiClipboardReadResult

    /** 读取是否需要拉起瞬态聚焦窗口（后台）；控制器据此决定是否进入执行互斥门闩。 */
    fun clipboardReadRequiresFocus(): Boolean = false

    /** 写系统纯文本剪贴板；API 33+ 附敏感标记，审计只记动作不记正文。 */
    fun clipboardWrite(text: String): Boolean

    fun memoryJson(): JSONObject

    fun putMemory(key: String, value: String): Boolean

    fun deleteMemory(key: String): Boolean

    /** 口令加密备份导出；失败返回 null。 */
    fun exportBackup(passphrase: String): String?

    /** 全量校验通过后原子替换；口令错误或载荷损坏返回 `REJECTED` 且现状零损坏。 */
    fun importBackup(backup: String, passphrase: String): ApiBackupImportResult

    /** 空闲态清空运行日志与截图并归零配额统计；忙碌判定由调用方负责。 */
    /** null 表示本机执行槽被占用。 */
    fun clearRuntimeLogs(): Boolean?

    /** 最近一次语音转录。 */
    fun voiceTranscript(): ApiVoiceTranscript

    /**
     * 本次将走手机麦且未授 RECORD_AUDIO 时返回统一缺权规格（t0197），
     * 控制器据此直接回 403 而非静默超时空转录；板载麦路由返回 null。
     */
    fun phoneMicPermissionBlock(): OptionalPermissionSpec? = null

    /** 触发一轮收音并在有界时间内等待识别终态；并发占用/启动失败须显式返回。 */
    fun listenForTranscript(timeoutMs: Long): ApiVoiceListenResult

    fun pointerPolicy(): String

    fun themeMode(): String

    /** 配置主题变更后把夜间模式应用到 App（t0198 起由 PATCH 统一路径触发）。 */
    fun applyThemeMode() = Unit

    /** 收音源策略落盘后同步给语音运行时与固件。 */
    fun applyVoiceSourceMode()

    /** 配置落盘后按最新配置同步 HTTP 监听（端口热切换 / `api_enabled=false` 停服）。 */
    fun syncApiListener(expected: AgentConfig, reservedSocket: java.net.ServerSocket?)

    /**
     * 远程改名：transform 在存储锁内基于最新快照执行，端点只表达字段增量，
     * 避免锁外旧快照把并发写入的同组字段回滚；落盘成功后刷新 mDNS 广播。
     */
    fun saveDeviceIdentity(transform: (AgentConfig) -> AgentConfig?): AgentConfig?

    fun probeVlm(profile: VlmProfile): VlmProbeOutcome

    fun runtimeLogReader(): RuntimeLogReader

    // ---- t0151 高阶面（默认实现保证既有替身零改动可编译，生产由 StandaloneAgentHost 落地） ----

    /** 流式上传媒体到系统相册；实现负责体积上限、类型校验与失败残留清理。 */
    fun uploadMedia(
        input: java.io.InputStream,
        declaredBytes: Long,
        contentType: String?,
        fileName: String?,
    ): ApiMediaUploadResult = ApiMediaUploadResult(ok = false, errorCode = "UNSUPPORTED", error = "媒体上传未实现")

    /**
     * 相册媒体摘要列表；无任何媒体权限时回 Missing 由控制层转统一缺权结构（t0180）。
     * 无默认实现：每个 runtime 必须显式声明，禁止静默空列表绕过密封防线。
     */
    fun listMedia(limit: Int): ApiMediaListResult

    /** 按 media_id 回读原始字节；无权回 Missing、真不存在回 NotFound，控制层不得混淆两者。 */
    fun downloadMedia(mediaId: Long): ApiMediaDownloadResult

    /** 全部已注册可选权限的实时授予状态视图（t0180 框架批）。 */
    fun permissionStatusJson(): JSONObject

    /** 按需拉起授权（方案 A）：调用方须已向用户说明并征得同意。 */
    fun requestOptionalPermission(permissionId: String): ApiPermissionRequestOutcome

    /** 删除本应用写入的媒体项；无权或不存在返回 false。 */
    fun deleteMedia(mediaId: Long): Boolean = false

    /** 程序化拍照并落盘（t0184）：未授相机回 Missing，拍照失败回 Failed。 */
    fun capturePhoto(): ApiCameraCaptureResult

    /** 单次当前位置（t0184）：无定位权限回 Missing，服务未开/无修复回 Unavailable。 */
    fun currentLocation(): ApiLocationResult

    /** 直接拨号（t0184）：未授拨号权限回 Missing 并保证不触发拨号。 */
    fun dialPhone(number: String): ApiDialResult

    /** 通知内容读取（t0184）：通知使用权未开回 Missing，不再以空列表伪装。 */
    fun notificationsList(packageName: String?, sinceMs: Long?, limit: Int): ApiNotificationsResult

    fun clearNotificationsCache() = Unit

    fun screenJson(): JSONObject = JSONObject()
        .put("ok", true)
        .put("interactive", false)
        .put("keyguard_locked", false)
        .put("keyguard_secure", false)
        .put("keep_awake_enabled", false)

    fun setKeepAwake(enabled: Boolean): Boolean = false

    fun wakeScreen(dismissSwipe: Boolean): ApiScreenWakeResult =
        ApiScreenWakeResult(state = "WAKE_FAILED", interactive = false, keyguardLocked = false, keyguardSecure = false)

    /** 受控根目录列表（t0183 / t0226）：app 根免权、public 根映射外部存储根目录并须所有文件访问授权。 */
    fun listManagedFiles(path: String, limit: Int): ApiFilesListResult

    /** 受控根目录文件直读（t0183 / t0226）。 */
    fun readManagedFile(path: String): ApiFileReadResult

    /** 删除受控根目录内单个普通文件（t0226 读删分离）：app 根可删，public 根仅可删自有上传文件。 */
    fun deleteManagedFile(path: String): ApiFileDeleteResult

    /** 写 App 专属下载目录（t0183，无需系统权限）；公共目录写入走 uploadFile 并由其门禁。 */
    fun writeAppFile(
        input: java.io.InputStream,
        declaredBytes: Long,
        contentType: String?,
        fileName: String?,
    ): ApiFileUploadResult

    /** 所有文件访问是否已授予（公共目录读写门禁）。 */
    fun isAllFilesAccessGranted(): Boolean

    /** 通讯录查询（t0183）：无权回 Missing，不得以空列表伪装。 */
    fun queryContacts(query: String?, limit: Int, offset: Int): ApiContactsResult

    /** 短信查询（t0183）：无权回 Missing；审计不得记录正文。 */
    fun querySms(limit: Int, offset: Int): ApiSmsResult

    /** 流式上传任意文件到公共 Download 目录（t0156）；实现负责上限/时限/残留清理。 */
    fun uploadFile(
        input: java.io.InputStream,
        declaredBytes: Long,
        contentType: String?,
        fileName: String?,
    ): ApiFileUploadResult = ApiFileUploadResult(ok = false, errorCode = "UNSUPPORTED", error = "文件上传未实现")
}

/** 媒体上传结果；errorCode 供控制层映射 HTTP 状态（400 类型 / 413 体积 / 409 并发）。 */
internal data class ApiMediaUploadResult(
    val ok: Boolean,
    val mediaId: Long = -1L,
    val mimeType: String = "",
    val sizeBytes: Long = 0L,
    val displayName: String = "",
    val contentUri: String = "",
    val errorCode: String = "",
    val error: String = "",
)

internal data class ApiMediaDownload(
    val stream: java.io.InputStream,
    val contentType: String,
    val displayName: String,
    val sizeBytes: Long = -1L,
)

/** 相册列表结果：无权禁止静默降级，必须由控制层回统一缺权结构。 */
internal sealed interface ApiMediaListResult {
    data class Ready(val json: JSONObject) : ApiMediaListResult
    data class Missing(val permissionId: String) : ApiMediaListResult
}

/** 媒体下载结果：Found 流式回读；Missing 回缺权结构；NotFound 真不存在回 404。 */
internal sealed interface ApiMediaDownloadResult {
    data class Found(val download: ApiMediaDownload) : ApiMediaDownloadResult
    data class Missing(val permissionId: String) : ApiMediaDownloadResult
    data object NotFound : ApiMediaDownloadResult
}

/** 受控文件列表结果（t0183 / t0226）：Ready 回条目，Missing 回缺权，NotFound 回 404，InvalidPath 回 400。 */
internal sealed interface ApiFilesListResult {
    data class Ready(val json: JSONObject) : ApiFilesListResult
    data class Missing(val permissionId: String) : ApiFilesListResult
    data class InvalidPath(val message: String) : ApiFilesListResult
    data object NotFound : ApiFilesListResult
    data class Failed(val message: String) : ApiFilesListResult
}

/** 受控文件删除结果（t0226）：Deleted 回 200，Forbidden 回 403，NotFound 回 404，InvalidPath 回 400。 */
internal sealed interface ApiFileDeleteResult {
    data class Deleted(val path: String) : ApiFileDeleteResult
    data class Missing(val permissionId: String) : ApiFileDeleteResult
    data class InvalidPath(val message: String) : ApiFileDeleteResult
    data class Forbidden(val message: String) : ApiFileDeleteResult
    data object NotFound : ApiFileDeleteResult
    data class Failed(val message: String) : ApiFileDeleteResult
}

/** 受控文件直读结果（t0183）。 */
internal sealed interface ApiFileReadResult {
    data class Found(
        val stream: java.io.InputStream,
        val contentType: String,
        val sizeBytes: Long,
    ) : ApiFileReadResult
    data class Missing(val permissionId: String) : ApiFileReadResult
    data class InvalidPath(val message: String) : ApiFileReadResult
    data object NotFound : ApiFileReadResult
}

/** 通讯录查询结果（t0183）。 */
internal sealed interface ApiContactsResult {
    data class Ready(val json: JSONObject) : ApiContactsResult
    data class Missing(val permissionId: String) : ApiContactsResult
    data class Failed(val message: String) : ApiContactsResult
}

/** 短信查询结果（t0183）。 */
internal sealed interface ApiSmsResult {
    data class Ready(val json: JSONObject) : ApiSmsResult
    data class Missing(val permissionId: String) : ApiSmsResult
    data class Failed(val message: String) : ApiSmsResult
}

/** 程序化拍照结果（t0184）：成功回 app 根相对路径，调用方凭路径经文件直读取回。 */
internal sealed interface ApiCameraCaptureResult {
    data class Captured(val path: String, val sizeBytes: Long) : ApiCameraCaptureResult
    data class Missing(val permissionId: String) : ApiCameraCaptureResult
    data class Failed(val message: String) : ApiCameraCaptureResult
}

/** 单次定位结果（t0184）。 */
internal sealed interface ApiLocationResult {
    data class Located(
        val latitude: Double,
        val longitude: Double,
        val accuracyMeters: Float,
        val timeMs: Long,
    ) : ApiLocationResult
    data class Missing(val permissionId: String) : ApiLocationResult
    data class Unavailable(val message: String) : ApiLocationResult
}

/** 直接拨号结果（t0184）。 */
internal sealed interface ApiDialResult {
    data object Launched : ApiDialResult
    data class Missing(val permissionId: String) : ApiDialResult
    data object InvalidNumber : ApiDialResult
    data object LaunchFailed : ApiDialResult
}

/** 通知内容读取结果（t0184）。 */
internal sealed interface ApiNotificationsResult {
    data class Ready(val json: JSONObject) : ApiNotificationsResult
    data class Missing(val permissionId: String) : ApiNotificationsResult
}

/** 按需拉起授权结果（t0180 方案 A）。 */
internal sealed interface ApiPermissionRequestOutcome {
    data object AlreadyGranted : ApiPermissionRequestOutcome
    data object Launched : ApiPermissionRequestOutcome
    data object UnknownPermission : ApiPermissionRequestOutcome
    data object LaunchFailed : ApiPermissionRequestOutcome
    data object UnsupportedInMinimalMode : ApiPermissionRequestOutcome
}

/** 文件上传结果；errorCode 供控制层映射 HTTP 状态（400 参数 / 408 时限 / 409 并发 / 413 体积 / 500 写入）。 */
internal data class ApiFileUploadResult(
    val ok: Boolean,
    val displayName: String = "",
    val mimeType: String = "",
    val sizeBytes: Long = 0L,
    val contentUri: String = "",
    val path: String = "",
    val errorCode: String = "",
    val error: String = "",
)

/** 亮屏结果状态：AWAKE / WOKE_LOCKED / UNLOCKED / LOCKED_SECURITY_REQUIRED / WAKE_FAILED。 */
internal data class ApiScreenWakeResult(
    val state: String,
    val interactive: Boolean,
    val keyguardLocked: Boolean,
    val keyguardSecure: Boolean,
)
