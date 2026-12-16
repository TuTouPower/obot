package com.obot.app.api

import com.obot.app.agent.AgentAction
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.ExecutionResult
import com.obot.app.agent.RuntimeLogReader
import com.obot.app.agent.RuntimeLogTask
import com.obot.app.agent.RuntimeLogTaskMeta
import com.obot.app.agent.RuntimeLogTaskSummary
import com.obot.app.agent.RuntimeLogUsage
import com.obot.app.agent.VlmProbeOutcome
import com.obot.app.agent.VlmProbeStatus
import com.obot.app.agent.VlmProfile
import org.json.JSONArray
import org.json.JSONObject

/** 变体路由测试用最小运行时：不触达 Android 依赖，只回答路由需要的字段。 */
internal open class EditionTestRuntime : OpenApiRuntime {
    var busy = false
    var lastGoal: String? = null
    private val prefsLock = Any()
    @Volatile var storedConfig: com.obot.app.agent.AgentConfig =
        com.obot.app.agent.AgentConfig(apiEnabled = true)

    override fun isExecutionBusy(): Boolean = busy

    override fun startTask(goal: String, onFinished: (ApiTaskResult) -> Unit): Boolean {
        lastGoal = goal
        busy = true
        return true
    }

    override fun submitFollowUp(answer: String, onFinished: (ApiTaskResult) -> Unit): Boolean = true

    override fun stopAll(): Long {
        busy = false
        return 5L
    }

    override fun observation(includeScreenshot: Boolean): JSONObject = JSONObject()
        .put("ok", true)
        .put("foreground_package", "com.obot.testapp")

    override fun execute(action: AgentAction): ExecutionResult = ExecutionResult(true, "已执行")

    override fun peripheralJson(): JSONObject = JSONObject()
        .put("connected", false)
        .put("transport", "none")
        .put("link_summary", "外设未连接")

    override fun connectPeripheral(): Boolean = true
    override fun disconnectPeripheral(): Boolean = true
    override fun unpairPeripheral(): Boolean = true
    override fun upgradePeripheralFirmware(): Boolean = true

    override fun wakeWordsJson(): JSONObject = JSONObject().put("wake_words", JSONArray())

    override fun selectWakeWord(wordId: String): Boolean = true
    override fun speak(text: String): Boolean = true
    override fun triggerListen(): Boolean = true

    override fun historyJson(): JSONArray = JSONArray()
    override fun clearHistory() = Unit

    override fun currentConfig(): AgentConfig = storedConfig
    override fun saveConfig(config: AgentConfig): Boolean = synchronized(prefsLock) {
        storedConfig = config
        true
    }
    override fun updateConfig(transform: (AgentConfig) -> AgentConfig?): AgentConfig? =
        synchronized(prefsLock) {
            val updated = transform(storedConfig) ?: return@synchronized null
            storedConfig = updated
            updated
        }

    override fun deviceJson(): JSONObject = JSONObject()
        .put(OpenApiController.DEVICE_ID, "dev-1")
        .put(OpenApiController.DEVICE_NAME, "桥-01")
        .put(OpenApiController.DEVICE_EDITION, "standalone")
        .put("peripheral_link", "none")

    override fun saveDeviceIdentity(transform: (AgentConfig) -> AgentConfig?): AgentConfig? =
        updateConfig(transform) ?: storedConfig

    override fun probeVlm(profile: VlmProfile): VlmProbeOutcome =
        VlmProbeOutcome(VlmProbeStatus.PASSED, "unused")

    override fun runtimeLogReader(): RuntimeLogReader = EmptyRuntimeLogReader

    var lastScreenshotMaxShortSide: Int = 0
    var lastScreenshotQuality: Int = 0
    var lastListenTimeoutMs: Long = 0

    override fun listMedia(limit: Int): ApiMediaListResult = ApiMediaListResult.Ready(
        JSONObject()
            .put("ok", true)
            .put("scope", "unavailable")
            .put("items", JSONArray())
    )

    override fun downloadMedia(mediaId: Long): ApiMediaDownloadResult = ApiMediaDownloadResult.NotFound

    override fun permissionStatusJson(): JSONObject = JSONObject()
        .put("ok", true)
        .put("permissions", JSONArray())

    override fun requestOptionalPermission(permissionId: String): ApiPermissionRequestOutcome =
        ApiPermissionRequestOutcome.UnknownPermission

    override fun listManagedFiles(path: String, limit: Int): ApiFilesListResult =
        ApiFilesListResult.Ready(JSONObject().put("ok", true).put("entries", JSONArray()))

    override fun readManagedFile(path: String): ApiFileReadResult = ApiFileReadResult.NotFound

    override fun deleteManagedFile(path: String): ApiFileDeleteResult = ApiFileDeleteResult.NotFound

    override fun writeAppFile(
        input: java.io.InputStream,
        declaredBytes: Long,
        contentType: String?,
        fileName: String?,
    ): ApiFileUploadResult = ApiFileUploadResult(ok = false, errorCode = "UNSUPPORTED", error = "未实现")

    override fun isAllFilesAccessGranted(): Boolean = false

    override fun queryContacts(query: String?, limit: Int, offset: Int): ApiContactsResult =
        ApiContactsResult.Missing("contacts_read")

    override fun querySms(limit: Int, offset: Int): ApiSmsResult = ApiSmsResult.Missing("sms_read")

    override fun capturePhoto(): ApiCameraCaptureResult =
        ApiCameraCaptureResult.Missing("camera_capture")

    override fun currentLocation(): ApiLocationResult =
        ApiLocationResult.Unavailable("未实现")

    override fun dialPhone(number: String): ApiDialResult = ApiDialResult.Missing("call_phone")

    override fun notificationsList(
        packageName: String?,
        sinceMs: Long?,
        limit: Int,
    ): ApiNotificationsResult = ApiNotificationsResult.Missing("notification_listener")

    override fun captureScreenshot(maxShortSide: Int, quality: Int): ApiScreenshot {
        lastScreenshotMaxShortSide = maxShortSide
        lastScreenshotQuality = quality
        return ApiScreenshot.Jpeg(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()), 1080, 2400)
    }

    override fun installedApps(query: String): List<Pair<String, String>> =
        listOf("com.obot.testapp" to "测试应用")
            .filter { query.isEmpty() || it.first.contains(query) || it.second.contains(query) }

    override fun readinessJson(): JSONObject = JSONObject()
        .put("ok", true)
        .put("edition", "standalone")
        .put("vlm_applicable", true)
        .put("all_ready", true)

    override fun auditEntries(limit: Int): JSONArray = JSONArray()

    override fun resolveElement(target: String, signature: String?): ApiElementResolution =
        ApiElementResolution.Resolved(
            action = AgentAction.Tap(500, 500),
            ref = "@1",
            label = target,
            matchedBy = "exact",
        )

    override fun openUrl(uri: String): ApiOpenUrlResult =
        if (uri.startsWith("obot://")) {
            ApiOpenUrlResult(ok = true, foregroundPackage = "com.obot.app")
        } else {
            ApiOpenUrlResult(ok = false, allowed = false, reason = "不允许")
        }

    override fun clipboardRead(): ApiClipboardReadResult = ApiClipboardReadResult.Read("")
    override fun clipboardWrite(text: String): Boolean = true
    override fun memoryJson(): JSONObject = JSONObject()
    override fun putMemory(key: String, value: String): Boolean = true
    override fun deleteMemory(key: String): Boolean = true
    override fun exportBackup(passphrase: String): String? = "{}"
    override fun importBackup(backup: String, passphrase: String): ApiBackupImportResult =
        ApiBackupImportResult.OK
    override fun clearRuntimeLogs(): Boolean = true
    override fun voiceTranscript(): ApiVoiceTranscript = ApiVoiceTranscript()
    override fun listenForTranscript(timeoutMs: Long): ApiVoiceListenResult {
        lastListenTimeoutMs = timeoutMs
        return ApiVoiceListenResult.Completed(ApiVoiceTranscript(text = "完成", final = true, atMs = 1L))
    }

    override fun pointerPolicy(): String = storedConfig.pointerPolicy.storageValue
    override fun themeMode(): String = storedConfig.themeMode.storageValue
    override fun applyVoiceSourceMode() = Unit
    override fun syncApiListener(expected: AgentConfig, reservedSocket: java.net.ServerSocket?) {
        reservedSocket?.close()
    }
}

private object EmptyRuntimeLogReader : RuntimeLogReader {
    override fun listTasks(): List<RuntimeLogTaskSummary> = emptyList()
    override fun readTask(taskId: String): RuntimeLogTask? = null
    override fun readTaskMeta(taskId: String): RuntimeLogTaskMeta? = null
    override fun readScreenshot(taskId: String, step: Int): ByteArray? = null
    override fun usage(): RuntimeLogUsage = RuntimeLogUsage(0, 100)
}
