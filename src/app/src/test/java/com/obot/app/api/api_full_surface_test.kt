package com.obot.app.api

import com.obot.app.agent.AgentAction
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.AgentPackages
import com.obot.app.agent.AgentScopeMode
import com.obot.app.agent.ExecutionResult
import com.obot.app.agent.InMemorySecretStore
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.RuntimeLogReader
import com.obot.app.agent.RuntimeLogTask
import com.obot.app.agent.RuntimeLogTaskMeta
import com.obot.app.agent.RuntimeLogTaskSummary
import com.obot.app.agent.RuntimeLogUsage
import com.obot.app.agent.VlmProbeOutcome
import com.obot.app.agent.VlmProbeStatus
import com.obot.app.agent.VlmProfile
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.agent.testAgentConfig
import com.obot.app.input.ClipboardFocusReadResult
import com.obot.app.input.ClipboardFocusReader
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import android.view.accessibility.AccessibilityWindowInfo
import com.obot.app.service.ObotAccessibilityService
import com.obot.app.service.ObservedWindow
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** t0147 基础能力面：逐路由参数/方法/互斥/围栏与二进制截图、设置热更、备份往返。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class ApiFullSurfaceTest {
    private class SurfaceRuntime : OpenApiRuntime {
        private val SUPPORTED_UPLOAD_MIMES = setOf("image/jpeg", "image/png", "image/webp", "video/mp4")
        var busy = false
        var minimalMode = false
        override fun minimalModeEnabled(): Boolean = minimalMode
        var config = testAgentConfig().copy(apiEnabled = true, apiPort = 8765)
        var screenshot: ApiScreenshot = ApiScreenshot.Jpeg(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1), 1080, 2400)
        var lastShotShortSide = -1
        var lastShotQuality = -1
        var element: ApiElementResolution =
            ApiElementResolution.Resolved(AgentAction.Tap(120, 340), "@3", "搜索", "suffix")
        var lastSignature: String? = null
        var openUrl = ApiOpenUrlResult(ok = true, foregroundPackage = "com.obot.testapp")
        var clipboard: String? = "旧内容"
        var clipboardReadResult: ApiClipboardReadResult? = null
        var clipboardNeedsFocus = false
        var clipboardReadCalls = 0
        val clipboardWrites = mutableListOf<String>()
        val memory = linkedMapOf<String, String>()
        var backupExport: String? = "{\"format\":\"obot-agent-backup-v1\"}"
        var importResult = ApiBackupImportResult.OK
        val imported = mutableListOf<String>()
        var clearLogs = 0
        var transcript = ApiVoiceTranscript()
        var listenResult: ApiVoiceListenResult = ApiVoiceListenResult.Completed(
            ApiVoiceTranscript(text = "打开设置", final = true, atMs = 7L),
        )
        var lastListenTimeout = 0L
        var pointer = "auto"
        var theme = "system"
        var voiceApplied = 0
        var listenerSyncs = 0
        val executed = mutableListOf<AgentAction>()
        var throwOnExecute = false
        var executeResult: ExecutionResult? = null
        var executeHook: ((AgentAction) -> ExecutionResult?)? = null
        var observationOverride: JSONObject? = null
        var uploadedBytes: ByteArray? = null
        var uploadedContentType: String? = null
        var allFilesGranted = true
        var managedListMissingPermission: String? = null
        var managedListInvalidMessage: String? = null
        var managedListNotFound = false
        var managedFileMissingPermission: String? = null
        var managedFileBytes: ByteArray? = null
        var managedDeleteResult: ApiFileDeleteResult? = null
        var deletedManagedPaths = mutableListOf<String>()
        var contactsMissing = false
        var notificationsMissing = false
        var cameraMissing: String? = null
        var cameraFailedMessage: String? = null
        var locationOutcome: ApiLocationResult = ApiLocationResult.Unavailable("无定位")
        var dialOutcome: ApiDialResult = ApiDialResult.Launched
        var lastDialNumber: String? = null
        var smsMissing = false
        var mediaListMissingPermission: String? = null
        var mediaDownloadMissingPermission: String? = null
        var permissionRequestOutcome: ApiPermissionRequestOutcome = ApiPermissionRequestOutcome.Launched
        var lastPermissionRequestId: String? = null
        var deletedMediaIds = mutableListOf<Long>()
        var notificationsCleared = 0
        var keepAwakeApplied: Boolean? = null
        var wakeResult = ApiScreenWakeResult("AWAKE", interactive = true, keyguardLocked = false, keyguardSecure = false)
        var wakeDismissArg: Boolean? = null
        var uploadedFileBytes: ByteArray? = null
        var uploadedFileMime: String? = null
        var uploadedFileName: String? = null
        var fileStub: ApiFileUploadResult? = null
        var uploadStub: ApiMediaUploadResult? = null
        var lastNotifPackage: String? = null
        var lastNotifSince: Long? = null
        var lastNotifLimit: Int? = null
        val batchResetFlags = mutableListOf<Boolean>()
        val batchOpenUrlResetFlags = mutableListOf<Boolean>()
        var stopAfterFirstStep = false

        override fun isExecutionBusy(): Boolean = busy
        override fun startTask(goal: String, onFinished: (ApiTaskResult) -> Unit): Boolean = true
        override fun submitFollowUp(answer: String, onFinished: (ApiTaskResult) -> Unit): Boolean = true
        var stopCalls = 0
        override fun stopAll(): Long {
            stopCalls++
            busy = false
            return 7L
        }
        override fun observation(includeScreenshot: Boolean): JSONObject =
            observationOverride ?: JSONObject().put("ok", true)

        override fun execute(action: AgentAction): ExecutionResult {
            if (throwOnExecute) throw IllegalStateException("boom")
            executed += action
            return executeHook?.invoke(action) ?: executeResult ?: ExecutionResult(true, "")
        }

        override fun executeBatchStep(action: AgentAction, resetStop: Boolean): ExecutionResult {
            batchResetFlags += resetStop
            if (!resetStop && stopAfterFirstStep) {
                return ExecutionResult(
                    ok = false,
                    reason = "已急停",
                    error = com.obot.app.agent.ActionError(
                        code = com.obot.app.agent.ActionErrorCode.EXECUTION_ABORTED,
                        message = "已急停",
                        retryable = false,
                    ),
                )
            }
            return execute(action)
        }

        override fun uploadMedia(
            input: java.io.InputStream,
            declaredBytes: Long,
            contentType: String?,
            fileName: String?,
        ): ApiMediaUploadResult {
            uploadedContentType = contentType
            val bytes = input.readBytes()
            uploadedBytes = bytes
            uploadStub?.let { return it }
            return if (contentType in SUPPORTED_UPLOAD_MIMES && bytes.isNotEmpty()) {
                ApiMediaUploadResult(
                    ok = true, mediaId = 42L, mimeType = contentType!!, sizeBytes = bytes.size.toLong(),
                    displayName = fileName ?: "x.jpg", contentUri = "content://media/external/images/media/42",
                )
            } else {
                ApiMediaUploadResult(ok = false, errorCode = "UNSUPPORTED_MEDIA_TYPE", error = "不支持")
            }
        }

        override fun listMedia(limit: Int): ApiMediaListResult =
            mediaListMissingPermission?.let { ApiMediaListResult.Missing(it) }
                ?: ApiMediaListResult.Ready(
                    JSONObject()
                        .put("ok", true)
                        .put("scope", "app_written_only")
                        .put("items", JSONArray().put(JSONObject().put("media_id", 42L).put("display_name", "x.jpg")))
                )

        override fun downloadMedia(mediaId: Long): ApiMediaDownloadResult {
            mediaDownloadMissingPermission?.let { return ApiMediaDownloadResult.Missing(it) }
            return if (mediaId == 42L && uploadedBytes != null) {
                ApiMediaDownloadResult.Found(
                    ApiMediaDownload(
                        stream = java.io.ByteArrayInputStream(uploadedBytes!!),
                        contentType = "image/jpeg",
                        displayName = "x.jpg",
                        sizeBytes = uploadedBytes!!.size.toLong(),
                    )
                )
            } else {
                ApiMediaDownloadResult.NotFound
            }
        }

        override fun permissionStatusJson(): JSONObject = JSONObject()
            .put("ok", true)
            .put("permissions", JSONArray().put(
                JSONObject()
                    .put("id", "media_images")
                    .put("granted", false)
                    .put("auth_type", "runtime_dialog"),
            ))

        override fun requestOptionalPermission(permissionId: String): ApiPermissionRequestOutcome {
            lastPermissionRequestId = permissionId
            return permissionRequestOutcome
        }

        override fun deleteMedia(mediaId: Long): Boolean {
            deletedMediaIds += mediaId
            return mediaId == 42L
        }

        override fun notificationsList(
            packageName: String?,
            sinceMs: Long?,
            limit: Int,
        ): ApiNotificationsResult {
            lastNotifPackage = packageName
            lastNotifSince = sinceMs
            lastNotifLimit = limit
            return if (notificationsMissing) {
                ApiNotificationsResult.Missing("notification_listener")
            } else {
                ApiNotificationsResult.Ready(
                    JSONObject()
                        .put("ok", true)
                        .put("permission_granted", true)
                        .put("notifications", JSONArray())
                        .put("guidance", JSONObject.NULL),
                )
            }
        }

        override fun capturePhoto(): ApiCameraCaptureResult =
            cameraMissing?.let { ApiCameraCaptureResult.Missing(it) }
                ?: cameraFailedMessage?.let { ApiCameraCaptureResult.Failed(it) }
                ?: ApiCameraCaptureResult.Captured("app/capture-test.jpg", 3L)

        override fun currentLocation(): ApiLocationResult =
            locationOutcome

        override fun dialPhone(number: String): ApiDialResult {
            lastDialNumber = number
            return dialOutcome
        }

        override fun clearNotificationsCache() {
            notificationsCleared++
        }

        override fun screenJson(): JSONObject = JSONObject()
            .put("ok", true)
            .put("interactive", true)
            .put("keyguard_locked", false)
            .put("keyguard_secure", false)
            .put("keep_awake_enabled", keepAwakeApplied ?: false)

        override fun setKeepAwake(enabled: Boolean): Boolean {
            keepAwakeApplied = enabled
            return true
        }

        override fun wakeScreen(dismissSwipe: Boolean): ApiScreenWakeResult {
            wakeDismissArg = dismissSwipe
            return wakeResult
        }

        override fun uploadFile(
            input: java.io.InputStream,
            declaredBytes: Long,
            contentType: String?,
            fileName: String?,
        ): ApiFileUploadResult {
            val bytes = input.readBytes()
            uploadedFileBytes = bytes
            uploadedFileMime = contentType
            uploadedFileName = fileName
            fileStub?.let { return it }
            if (declaredBytes <= 0L) {
                return ApiFileUploadResult(ok = false, errorCode = "INVALID_CONTENT_LENGTH", error = "缺少长度")
            }
            if (fileName.isNullOrBlank() || fileName.contains('/') || fileName.contains('\\')) {
                return ApiFileUploadResult(ok = false, errorCode = "INVALID_FILE_NAME", error = "文件名无效")
            }
            return ApiFileUploadResult(
                ok = true,
                displayName = fileName,
                mimeType = contentType ?: "application/octet-stream",
                sizeBytes = bytes.size.toLong(),
                contentUri = "content://media/external/downloads/7",
                path = "public/Download/$fileName",
            )
        }

        override fun listManagedFiles(path: String, limit: Int): ApiFilesListResult {
            managedListMissingPermission?.let { return ApiFilesListResult.Missing(it) }
            managedListInvalidMessage?.let { return ApiFilesListResult.InvalidPath(it) }
            if (managedListNotFound) return ApiFilesListResult.NotFound
            return ApiFilesListResult.Ready(
                JSONObject()
                    .put("ok", true)
                    .put("root", path.substringBefore('/'))
                    .put("path", path)
                    .put("entries", JSONArray().put(
                        JSONObject().put("name", "hello.txt").put("path", "app/hello.txt")
                            .put("is_dir", false).put("size_bytes", 5L),
                    )),
            )
        }

        override fun readManagedFile(path: String): ApiFileReadResult {
            managedFileMissingPermission?.let { return ApiFileReadResult.Missing(it) }
            val bytes = managedFileBytes ?: return ApiFileReadResult.NotFound
            return ApiFileReadResult.Found(
                java.io.ByteArrayInputStream(bytes),
                "text/plain",
                bytes.size.toLong(),
            )
        }

        override fun deleteManagedFile(path: String): ApiFileDeleteResult {
            managedDeleteResult?.let { return it }
            if (path.isBlank()) return ApiFileDeleteResult.InvalidPath("缺少 path 参数")
            if (path.startsWith("public/") && !allFilesGranted) {
                return ApiFileDeleteResult.Missing("files_all")
            }
            if (path == "app" || path == "public") {
                return ApiFileDeleteResult.InvalidPath("不允许删除根目录")
            }
            deletedManagedPaths += path
            return ApiFileDeleteResult.Deleted(path)
        }

        override fun writeAppFile(
            input: java.io.InputStream,
            declaredBytes: Long,
            contentType: String?,
            fileName: String?,
        ): ApiFileUploadResult {
            val bytes = input.readBytes()
            uploadedFileBytes = bytes
            uploadedFileMime = contentType
            uploadedFileName = fileName
            return ApiFileUploadResult(
                ok = true,
                displayName = fileName ?: "app.txt",
                mimeType = contentType ?: "application/octet-stream",
                sizeBytes = bytes.size.toLong(),
                contentUri = "",
                path = "app/${fileName ?: "app.txt"}",
            )
        }

        override fun isAllFilesAccessGranted(): Boolean = allFilesGranted

        override fun queryContacts(query: String?, limit: Int, offset: Int): ApiContactsResult =
            if (contactsMissing) {
                ApiContactsResult.Missing("contacts_read")
            } else {
                ApiContactsResult.Ready(
                    JSONObject()
                        .put("ok", true)
                        .put("total", 1)
                        .put("contacts", JSONArray().put(
                            JSONObject().put("name", "张三").put("number", "13800000000"),
                        )),
                )
            }

        override fun querySms(limit: Int, offset: Int): ApiSmsResult =
            if (smsMissing) {
                ApiSmsResult.Missing("sms_read")
            } else {
                ApiSmsResult.Ready(
                    JSONObject()
                        .put("ok", true)
                        .put("total", 1)
                        .put("messages", JSONArray().put(
                            JSONObject().put("address", "10086").put("date_ms", 1L).put("body", "验证码"),
                        )),
                )
            }

        override fun peripheralJson(): JSONObject = JSONObject().put("connected", false)
        override fun connectPeripheral(): Boolean = true
        override fun disconnectPeripheral(): Boolean = true
        override fun unpairPeripheral(): Boolean = true
        override fun upgradePeripheralFirmware(): Boolean = true
        override fun wakeWordsJson(): JSONObject = JSONObject()
        override fun selectWakeWord(wordId: String): Boolean = true
        override fun speak(text: String): Boolean = true
        override fun triggerListen(): Boolean = true
        override fun historyJson(): JSONArray = JSONArray()
        override fun clearHistory() = Unit
        override fun currentConfig(): AgentConfig = config
        override fun saveConfig(config: AgentConfig): Boolean {
            this.config = config
            return true
        }

        override fun updateConfig(transform: (AgentConfig) -> AgentConfig?): AgentConfig? {
            val updated = transform(config) ?: return null
            config = updated
            pointer = updated.pointerPolicy.storageValue
            theme = updated.themeMode.storageValue
            return updated
        }

        override fun deviceJson(): JSONObject = JSONObject()
            .put(OpenApiController.DEVICE_ID, "dev-1")
            .put(OpenApiController.DEVICE_NAME, "手机A")
            .put(OpenApiController.DEVICE_EDITION, "standalone")
            .put("model", "Meizu 20")
            .put("android_version", "13")
            .put("screen_width", 1080)
            .put("screen_height", 2400)
            .put("battery_percent", 77)
            .put("charging", false)

        override fun saveDeviceIdentity(transform: (AgentConfig) -> AgentConfig?): AgentConfig? =
            transform(config)
        override fun probeVlm(profile: VlmProfile): VlmProbeOutcome =
            VlmProbeOutcome(VlmProbeStatus.PASSED, "")
        override fun runtimeLogReader(): RuntimeLogReader = EmptyReader

        override fun captureScreenshot(maxShortSide: Int, quality: Int): ApiScreenshot {
            lastShotShortSide = maxShortSide
            lastShotQuality = quality
            return screenshot
        }

        override fun installedApps(query: String): List<Pair<String, String>> = ApiApps.byScope(
            listOf(
                "com.obot.testapp" to "测试应用",
                "com.android.settings" to "设置",
                "com.tencent.mm" to "微信",
            ).filter { query.isEmpty() || it.first.contains(query) || it.second.contains(query) },
        ) { pkg -> AgentPackages.isPackageAllowed(pkg, config.scopeMode) }

        override fun readinessJson(): JSONObject = JSONObject()
            .put("ok", true)
            .put("edition", "standalone")
            .put("vlm_applicable", true)
            .put("all_ready", true)

        override fun auditEntries(limit: Int): JSONArray = JSONArray().apply {
            put(JSONObject().put("path", "/v1/health").put("status", 200))
        }

        override fun resolveElement(target: String, signature: String?): ApiElementResolution {
            lastSignature = signature
            return element
        }

        override fun openUrl(uri: String): ApiOpenUrlResult = openUrl

        override fun openUrlForBatch(uri: String, resetStop: Boolean): ApiOpenUrlResult {
            batchOpenUrlResetFlags += resetStop
            return openUrl(uri)
        }
        override fun clipboardRead(): ApiClipboardReadResult {
            clipboardReadCalls++
            return clipboardReadResult ?: ApiClipboardReadResult.Read(clipboard)
        }
        override fun clipboardReadRequiresFocus(): Boolean = clipboardNeedsFocus
        override fun clipboardWrite(text: String): Boolean {
            clipboardWrites += text
            clipboard = text
            return true
        }

        override fun memoryJson(): JSONObject = JSONObject().apply {
            memory.forEach { (k, v) -> put(k, v) }
        }

        override fun putMemory(key: String, value: String): Boolean {
            if (key !in memory && memory.size >= ApiMemoryPolicy.MAX_ENTRIES) return false
            memory[key] = value
            return true
        }

        override fun deleteMemory(key: String): Boolean = memory.remove(key) != null
        override fun exportBackup(passphrase: String): String? = backupExport

        override fun importBackup(backup: String, passphrase: String): ApiBackupImportResult {
            imported += backup
            return importResult
        }

        override fun clearRuntimeLogs(): Boolean {
            clearLogs++
            return true
        }

        override fun voiceTranscript(): ApiVoiceTranscript = transcript
        var phoneMicBlock: OptionalPermissionSpec? = null

        override fun phoneMicPermissionBlock(): OptionalPermissionSpec? = phoneMicBlock

        override fun listenForTranscript(timeoutMs: Long): ApiVoiceListenResult {
            lastListenTimeout = timeoutMs
            return listenResult
        }

        override fun pointerPolicy(): String = pointer
        override fun themeMode(): String = theme
        override fun applyVoiceSourceMode() {
            voiceApplied++
        }

        override fun syncApiListener(expected: AgentConfig, reservedSocket: ServerSocket?) {
            reservedSocket?.close()
            listenerSyncs++
        }
    }

    private object EmptyReader : RuntimeLogReader {
        override fun listTasks(): List<RuntimeLogTaskSummary> = emptyList()
        override fun readTask(taskId: String): RuntimeLogTask? = null
        override fun readTaskMeta(taskId: String): RuntimeLogTaskMeta? = null
        override fun readScreenshot(taskId: String, step: Int): ByteArray? = null
        override fun usage(): RuntimeLogUsage = RuntimeLogUsage(0, 100)
    }

    private var server: OpenApiHttpServer? = null
    private var auditRoot: File? = null

    @After
    fun tearDown() {
        server?.stop()
        auditRoot?.deleteRecursively()
    }

    private fun request(method: String, path: String, body: String = "", query: Map<String, String> = emptyMap()) =
        ApiHttpRequest(
            method = method,
            path = path,
            query = query,
            headers = emptyMap(),
            body = body.toByteArray(),
            remoteAddress = "192.168.1.30",
        )

    private fun controller(
        runtime: SurfaceRuntime,
        audit: ApiAuditLog? = null,
    ) = OpenApiController(runtime, auditLog = audit)

    private fun json(response: ApiHttpResponse): JSONObject = response.json!!

    // ---- screenshot ----

    @Test
    fun `screenshot query bounds default and typed errors never carry image bytes`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        val ok = api.handle(request("GET", "/v1/screenshot", query = mapOf("max_short_side" to "600", "quality" to "55")))
        assertEquals(200, ok.status)
        assertEquals("image/jpeg", ok.contentType)
        assertTrue(ok.bytes!!.isNotEmpty())
        assertEquals(600, runtime.lastShotShortSide)
        assertEquals(55, runtime.lastShotQuality)

        val defaults = api.handle(request("GET", "/v1/screenshot"))
        assertEquals(200, defaults.status)
        assertEquals(runtime.config.captureMaxShortSide, runtime.lastShotShortSide)
        assertEquals(ApiLimits.DEFAULT_JPEG_QUALITY, runtime.lastShotQuality)

        listOf(
            mapOf("quality" to "39"),
            mapOf("quality" to "96"),
            mapOf("max_short_side" to "479"),
            mapOf("max_short_side" to "1081"),
            mapOf("max_short_side" to "abc"),
        ).forEach { query ->
            val bad = api.handle(request("GET", "/v1/screenshot", query = query))
            assertEquals("$query", 400, bad.status)
            assertNull(bad.bytes)
        }

        runtime.screenshot = ApiScreenshot.Locked
        val locked = api.handle(request("GET", "/v1/screenshot"))
        assertEquals(403, locked.status)
        assertEquals("SCREENSHOT_LOCKED", json(locked).getString("error_code"))
        assertNull(locked.bytes)

        runtime.config = runtime.config.copy(riskGuardEnabled = true)
        runtime.screenshot = ApiScreenshot.SecureFrame
        val secure = api.handle(request("GET", "/v1/screenshot"))
        assertEquals(403, secure.status)
        assertEquals("SCREENSHOT_SECURE_BLOCKED", json(secure).getString("error_code"))
        assertNull(secure.bytes)

        runtime.config = runtime.config.copy(riskGuardEnabled = false)
        val secureOff = api.handle(request("GET", "/v1/screenshot"))
        assertEquals(503, secureOff.status)
        assertNull(secureOff.bytes)

        runtime.screenshot = ApiScreenshot.Failed("限频")
        val failed = api.handle(request("GET", "/v1/screenshot"))
        assertEquals(503, failed.status)
        assertEquals("SCREENSHOT_FAILED", json(failed).getString("error_code"))
        assertNull(failed.bytes)

        assertEquals(405, api.handle(request("POST", "/v1/screenshot")).status)
    }

    // ---- queries ----

    @Test
    fun `apps readiness audit and device queries validate parameters and expose real structure`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        val apps = api.handle(request("GET", "/v1/apps", query = mapOf("query" to "微信")))
        assertEquals(200, apps.status)
        assertEquals(1, json(apps).getInt("count"))

        val tooLong = api.handle(request("GET", "/v1/apps", query = mapOf("query" to "x".repeat(ApiLimits.MAX_QUERY_CHARS + 1))))
        assertEquals(400, tooLong.status)
        assertEquals(405, api.handle(request("POST", "/v1/apps")).status)

        // DEV_TEST 围栏：第三方应用必须被过滤掉。
        runtime.config = runtime.config.copy(scopeMode = AgentScopeMode.DEV_TEST)
        val fenced = json(api.handle(request("GET", "/v1/apps"))).getJSONArray("apps")
        val packages = (0 until fenced.length()).map { fenced.getJSONObject(it).getString("package") }
        assertTrue(packages.contains("com.obot.testapp"))
        assertFalse(packages.contains("com.tencent.mm"))

        val readiness = api.handle(request("GET", "/v1/readiness"))
        assertEquals(200, readiness.status)
        assertTrue(json(readiness).getBoolean("all_ready"))
        assertEquals(405, api.handle(request("POST", "/v1/readiness")).status)

        assertEquals(200, api.handle(request("GET", "/v1/audit", query = mapOf("limit" to "10"))).status)
        assertEquals(400, api.handle(request("GET", "/v1/audit", query = mapOf("limit" to "0"))).status)
        assertEquals(400, api.handle(request("GET", "/v1/audit", query = mapOf("limit" to "501"))).status)

        val device = json(api.handle(request("GET", "/v1/device"))).getJSONObject("device")
        assertEquals("Meizu 20", device.getString("model"))
        assertEquals("13", device.getString("android_version"))
        assertEquals(1080, device.getInt("screen_width"))
        assertEquals(77, device.getInt("battery_percent"))
        assertFalse(device.getBoolean("charging"))
    }

    // ---- tap_element / wait / open_url ----

    @Test
    fun `tap element maps resolved ambiguous stale and missing outcomes to typed responses`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        val resolved = api.handle(request("POST", "/v1/actions/tap_element", """{"target":"搜索","signature":"sig"}"""))
        assertEquals(200, resolved.status)
        assertEquals("tap", json(resolved).getString("action"))
        assertEquals("@3", json(resolved).getString("ref"))
        assertEquals("suffix", json(resolved).getString("matched_by"))
        assertEquals("sig", runtime.lastSignature)
        assertEquals(1, runtime.executed.size)
        assertTrue(runtime.executed.first() is AgentAction.Tap)

        runtime.element = ApiElementResolution.Ambiguous("搜索", listOf("@2 内容区中", "@3 内容区右"))
        val ambiguous = api.handle(request("POST", "/v1/actions/tap_element", """{"target":"搜索"}"""))
        assertEquals(400, ambiguous.status)
        assertEquals("TARGET_AMBIGUOUS", json(ambiguous).getString("error_code"))
        assertTrue(json(ambiguous).getJSONArray("candidates").length() == 2)

        runtime.element = ApiElementResolution.Stale("@9")
        val stale = api.handle(request("POST", "/v1/actions/tap_element", """{"target":"@9"}"""))
        assertEquals(409, stale.status)
        assertEquals("STALE_TARGET", json(stale).getString("error_code"))

        runtime.element = ApiElementResolution.NotFound("不存在", "未找到")
        val missing = api.handle(request("POST", "/v1/actions/tap_element", """{"target":"不存在"}"""))
        assertEquals(400, missing.status)
        assertEquals("TARGET_NOT_FOUND", json(missing).getString("error_code"))

        assertEquals(400, api.handle(request("POST", "/v1/actions/tap_element", "{}")).status)
        assertEquals(405, api.handle(request("GET", "/v1/actions/tap_element")).status)
    }

    @Test
    fun `wait is bounded and forwarded as an adaptive wait action`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        val ok = api.handle(request("POST", "/v1/actions/wait", """{"ms":800}"""))
        assertEquals(200, ok.status)
        assertEquals("wait", json(ok).getString("action"))
        assertEquals(800, (runtime.executed.last() as AgentAction.Wait).ms)

        assertEquals(400, api.handle(request("POST", "/v1/actions/wait", """{"ms":99}""")).status)
        assertEquals(400, api.handle(request("POST", "/v1/actions/wait", """{"ms":15001}""")).status)
        assertEquals(400, api.handle(request("POST", "/v1/actions/wait", "{}")).status)

        runtime.busy = true
        assertEquals(409, api.handle(request("POST", "/v1/actions/wait", """{"ms":800}""")).status)
    }

    @Test
    fun `pinch double tap drag routes validate bounds and map typed outcomes`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        val pinch = api.handle(
            request("POST", "/v1/actions/pinch", """{"x":500,"y":400,"direction":"in","magnitude":"long"}"""),
        )
        assertEquals(200, pinch.status)
        assertEquals("pinch", json(pinch).getString("action"))
        val pinchAction = runtime.executed.last() as AgentAction.Pinch
        assertEquals(500, pinchAction.x)
        assertEquals(400, pinchAction.y)
        assertTrue(pinchAction.directionIn)
        assertEquals("long", pinchAction.magnitude)

        assertEquals(400, api.handle(request("POST", "/v1/actions/pinch", """{"x":500,"y":400,"direction":"sideways"}""")).status)
        assertEquals(400, api.handle(request("POST", "/v1/actions/pinch", """{"x":500,"y":400,"direction":"in","magnitude":"huge"}""")).status)
        assertEquals(400, api.handle(request("POST", "/v1/actions/pinch", """{"x":1001,"y":400,"direction":"in"}""")).status)
        assertEquals(400, api.handle(request("POST", "/v1/actions/pinch", """{"y":400,"direction":"in"}""")).status)
        assertEquals(405, api.handle(request("GET", "/v1/actions/pinch")).status)

        val tap = api.handle(request("POST", "/v1/actions/double_tap", """{"x":100,"y":200}"""))
        assertEquals(200, tap.status)
        assertEquals("double_tap", json(tap).getString("action"))
        assertEquals(110, (runtime.executed.last() as AgentAction.DoubleTap).intervalMs)
        assertEquals(400, api.handle(request("POST", "/v1/actions/double_tap", """{"x":100,"y":200,"interval_ms":10}""")).status)
        assertEquals(400, api.handle(request("POST", "/v1/actions/double_tap", """{"x":100,"y":200,"interval_ms":1001}""")).status)

        val drag = api.handle(
            request("POST", "/v1/actions/drag", """{"x1":100,"y1":200,"x2":300,"y2":400}"""),
        )
        assertEquals(200, drag.status)
        assertEquals("drag", json(drag).getString("action"))
        val dragAction = runtime.executed.last() as AgentAction.Drag
        assertEquals(450, dragAction.holdMs)
        assertEquals(600, dragAction.durationMs)
        assertEquals(400, api.handle(request("POST", "/v1/actions/drag", """{"x1":100,"y1":200,"x2":300,"y2":400,"hold_ms":5001}""")).status)
        assertEquals(400, api.handle(request("POST", "/v1/actions/drag", """{"x1":100,"y1":200,"x2":300,"y2":400,"duration_ms":99}""")).status)
        assertEquals(400, api.handle(request("POST", "/v1/actions/drag", """{"x1":100,"y1":200,"x2":300}""")).status)

        runtime.executeResult = ExecutionResult(
            ok = false,
            reason = "pinch 在相对鼠标路径不支持",
            error = com.obot.app.agent.ActionError(
                code = com.obot.app.agent.ActionErrorCode.ACTION_UNSUPPORTED,
                message = "pinch 在相对鼠标路径不支持",
                retryable = false,
            ),
        )
        val unsupported = api.handle(
            request("POST", "/v1/actions/pinch", """{"x":500,"y":500,"direction":"out"}"""),
        )
        assertEquals(409, unsupported.status)
        assertEquals("ACTION_UNSUPPORTED", json(unsupported).getString("error_code"))
        runtime.executeResult = null
    }

    @Test
    fun `key route forwards new system combos to the actuator`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        for (combo in listOf("recents", "notifications", "power", "volume_up", "volume_down")) {
            val response = api.handle(request("POST", "/v1/actions/key", """{"combo":"$combo"}"""))
            assertEquals(200, response.status)
            assertEquals("key", json(response).getString("action"))
            assertEquals(combo, (runtime.executed.last() as AgentAction.Key).combo)
        }
        assertEquals(400, api.handle(request("POST", "/v1/actions/key", "{}")).status)
    }

    @Test
    fun `batch executes steps in order and returns receipts with final observation`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)
        runtime.observationOverride = JSONObject().put("ok", true).put("foreground_package", "com.obot.testapp")

        val response = api.handle(
            request(
                "POST", "/v1/actions/batch",
                """{"steps":[{"action":"launch","package":"com.obot.testapp"},{"action":"wait","ms":300},{"action":"tap","x":100,"y":200}],"expect_package":"com.obot.testapp"}""",
            ),
        )
        assertEquals(200, response.status)
        val body = json(response)
        assertTrue(body.getBoolean("ok"))
        assertEquals(3, body.getInt("completed_steps"))
        assertTrue(body.isNull("stopped_at_index"))
        assertEquals(3, body.getJSONArray("steps").length())
        assertEquals("com.obot.testapp", body.getJSONObject("observation").getString("foreground_package"))
        assertEquals(
            listOf("Launch", "Wait", "Tap"),
            runtime.executed.map { it.javaClass.simpleName },
        )
        assertEquals(listOf(true, false, false), runtime.batchResetFlags)
    }

    @Test
    fun `batch rejects empty and oversized step arrays and unknown actions stop the batch`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        assertEquals(400, api.handle(request("POST", "/v1/actions/batch", """{"steps":[]}""")).status)
        val eleven = (1..11).joinToString(",") { """{"action":"wait","ms":100}""" }
        assertEquals(400, api.handle(request("POST", "/v1/actions/batch", """{"steps":[$eleven]}""")).status)
        assertEquals(400, api.handle(request("POST", "/v1/actions/batch", "{}")).status)
        assertEquals(405, api.handle(request("GET", "/v1/actions/batch")).status)

        val unknown = api.handle(
            request("POST", "/v1/actions/batch", """{"steps":[{"action":"wait","ms":100},{"action":"frobnicate"}]}"""),
        )
        assertEquals(200, unknown.status)
        val body = json(unknown)
        assertFalse(body.getBoolean("ok"))
        assertEquals(1, body.getInt("completed_steps"))
        assertEquals(1, body.getInt("stopped_at_index"))
        assertEquals("BAD_REQUEST", body.getString("error_code"))
    }

    @Test
    fun `batch short circuits on step failure expect mismatch and busy`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)
        runtime.executeHook = { action ->
            if (action is AgentAction.Tap) {
                ExecutionResult(
                    ok = false,
                    reason = "外设未连接",
                    error = com.obot.app.agent.ActionError(
                        code = com.obot.app.agent.ActionErrorCode.PERIPHERAL_DISCONNECTED,
                        message = "外设未连接",
                        retryable = false,
                    ),
                )
            } else {
                null
            }
        }
        val failed = api.handle(
            request(
                "POST", "/v1/actions/batch",
                """{"steps":[{"action":"wait","ms":100},{"action":"tap","x":1,"y":2},{"action":"home"}]}""",
            ),
        )
        assertEquals(200, failed.status)
        val failedBody = json(failed)
        assertEquals(1, failedBody.getInt("completed_steps"))
        assertEquals(1, failedBody.getInt("stopped_at_index"))
        assertEquals("PERIPHERAL_DISCONNECTED", failedBody.getString("error_code"))
        assertEquals(2, runtime.executed.size)

        runtime.executeHook = null
        val executedBeforeMismatch = runtime.executed.size
        runtime.observationOverride = JSONObject().put("ok", true).put("foreground_package", "com.other.app")
        val mismatch = api.handle(
            request(
                "POST", "/v1/actions/batch",
                """{"steps":[{"action":"wait","ms":100},{"action":"home"}],"expect_package":"com.obot.testapp"}""",
            ),
        )
        val mismatchBody = json(mismatch)
        assertEquals(0, mismatchBody.getInt("stopped_at_index"))
        assertEquals("EXPECT_PACKAGE_MISMATCH", mismatchBody.getString("error_code"))
        assertEquals(executedBeforeMismatch + 1, runtime.executed.size)
        assertTrue(runtime.executed.last() is AgentAction.Wait)

        val executedBeforeBusy = runtime.executed.size
        runtime.busy = true
        val busy = api.handle(
            request("POST", "/v1/actions/batch", """{"steps":[{"action":"wait","ms":100}]}"""),
        )
        assertEquals(409, busy.status)
        assertEquals("BUSY", json(busy).getString("error_code"))
        assertEquals(executedBeforeBusy, runtime.executed.size)
    }

    @Test
    fun `batch stops when hard stop lands between steps`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)
        runtime.executeHook = { action ->
            if (action is AgentAction.Wait) {
                runtime.stopAfterFirstStep = true
            }
            null
        }
        val response = api.handle(
            request(
                "POST", "/v1/actions/batch",
                """{"steps":[{"action":"wait","ms":100},{"action":"home"},{"action":"wait","ms":100}]}""",
            ),
        )
        assertEquals(200, response.status)
        val body = json(response)
        assertEquals(1, body.getInt("stopped_at_index"))
        assertEquals("EXECUTION_ABORTED", body.getString("error_code"))
        // 仅首步真正执行；第二步在透传停态下未下发执行体，第三步未触达。
        assertEquals(1, runtime.executed.size)
        assertEquals(listOf(true, false), runtime.batchResetFlags)
    }

    @Test
    fun `batch open url step forwards resetStop only on first step`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)
        val response = api.handle(
            request(
                "POST", "/v1/actions/batch",
                """{"steps":[{"action":"wait","ms":100},{"action":"open_url","uri":"obot://pair?mac=aa"},{"action":"home"}]}""",
            ),
        )
        assertEquals(200, response.status)
        assertTrue(json(response).getBoolean("ok"))
        // open_url 是第 2 步：不得 reset 急停态。
        assertEquals(listOf(false), runtime.batchOpenUrlResetFlags)
        assertEquals(listOf(true, false), runtime.batchResetFlags.filter { true }.take(0) + runtime.batchResetFlags)
    }

    @Test
    fun `batch tap element resolution failure stops with typed code`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)
        runtime.element = ApiElementResolution.NotFound("不存在", "未找到")
        val response = api.handle(
            request(
                "POST", "/v1/actions/batch",
                """{"steps":[{"action":"tap_element","target":"不存在"},{"action":"home"}]}""",
            ),
        )
        assertEquals(200, response.status)
        val body = json(response)
        assertEquals(0, body.getInt("stopped_at_index"))
        assertEquals("TARGET_NOT_FOUND", body.getString("error_code"))
        assertEquals(0, body.getInt("completed_steps"))
        assertEquals(0, runtime.executed.size)
    }

    @Test
    fun `batch short circuits on risk block and on hard stop mid batch`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)
        runtime.executeHook = { action ->
            if (action is AgentAction.Tap) {
                ExecutionResult(
                    ok = false,
                    reason = "风险拦截：支付确认",
                    error = com.obot.app.agent.ActionError(
                        code = com.obot.app.agent.ActionErrorCode.RISK_BLOCKED,
                        message = "风险拦截",
                        retryable = false,
                    ),
                )
            } else {
                null
            }
        }
        val risk = api.handle(
            request(
                "POST", "/v1/actions/batch",
                """{"steps":[{"action":"wait","ms":100},{"action":"tap","x":1,"y":2},{"action":"home"}]}""",
            ),
        )
        assertEquals(200, risk.status)
        assertEquals(1, json(risk).getInt("stopped_at_index"))
        assertEquals("RISK_BLOCKED", json(risk).getString("error_code"))
        assertEquals(2, runtime.executed.size)
        assertEquals(listOf(true, false), runtime.batchResetFlags)

        val stopRuntime = SurfaceRuntime()
        val stopApi = controller(stopRuntime)
        stopRuntime.executeHook = { action ->
            if (action is AgentAction.Wait) {
                ExecutionResult(
                    ok = false,
                    reason = "已急停",
                    error = com.obot.app.agent.ActionError(
                        code = com.obot.app.agent.ActionErrorCode.EXECUTION_ABORTED,
                        message = "已急停",
                        retryable = false,
                    ),
                )
            } else {
                null
            }
        }
        val stopped = stopApi.handle(
            request(
                "POST", "/v1/actions/batch",
                """{"steps":[{"action":"wait","ms":100},{"action":"home"}]}""",
            ),
        )
        assertEquals(200, stopped.status)
        assertEquals(0, json(stopped).getInt("stopped_at_index"))
        assertEquals("EXECUTION_ABORTED", json(stopped).getString("error_code"))
        assertEquals(1, stopRuntime.executed.size)
    }

    @Test
    fun `media error mappings and supported mime passthrough`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)
        fun upload(mime: String, bytes: ByteArray) = api.handle(
            ApiHttpRequest(
                method = "POST",
                path = "/v1/media",
                query = emptyMap(),
                headers = mapOf("content-type" to mime),
                body = ByteArray(0),
                remoteAddress = "127.0.0.1",
                bodyStream = java.io.ByteArrayInputStream(bytes),
                declaredBodyBytes = bytes.size.toLong(),
            ),
        )

        val png = upload("image/png", byteArrayOf(1, 2, 3, 4))
        assertEquals(200, png.status)
        assertEquals("image/png", json(png).getString("mime_type"))
        val mp4 = upload("video/mp4", byteArrayOf(5, 6, 7, 8))
        assertEquals(200, mp4.status)
        assertEquals("video/mp4", json(mp4).getString("mime_type"))

        val unsupported = upload("text/plain", byteArrayOf(9))
        assertEquals(400, unsupported.status)
        assertEquals("UNSUPPORTED_MEDIA_TYPE", json(unsupported).getString("error_code"))

        runtime.uploadStub = ApiMediaUploadResult(ok = false, errorCode = "TOO_LARGE", error = "超过上限")
        val tooLarge = upload("image/jpeg", byteArrayOf(1))
        assertEquals(413, tooLarge.status)
        assertEquals("TOO_LARGE", json(tooLarge).getString("error_code"))
    }

    @Test
    fun `managed files list read and app write flow through controller`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        val list = api.handle(request("GET", "/v1/files/list", query = mapOf("path" to "app")))
        assertEquals(200, list.status)
        assertEquals("hello.txt", json(list).getJSONArray("entries").getJSONObject(0).getString("name"))

        runtime.managedFileBytes = "managed-bytes".toByteArray()
        val read = api.handle(request("GET", "/v1/files/read", query = mapOf("path" to "app/hello.txt")))
        assertEquals(200, read.status)
        assertEquals("managed-bytes", read.stream!!.readBytes().decodeToString())

        val write = api.handle(
            ApiHttpRequest(
                method = "POST",
                path = "/v1/files",
                query = mapOf("root" to "app"),
                headers = mapOf("content-type" to "text/plain", "x-file-name" to "note.txt"),
                body = ByteArray(0),
                remoteAddress = "127.0.0.1",
                bodyStream = java.io.ByteArrayInputStream("app-write".toByteArray()),
                declaredBodyBytes = 9L,
            ),
        )
        assertEquals(200, write.status)
        assertEquals("app/note.txt", json(write).getString("path"))
        assertTrue(runtime.uploadedFileBytes!!.contentEquals("app-write".toByteArray()))

        runtime.managedListInvalidMessage = "路径超出允许根目录"
        val invalid = api.handle(request("GET", "/v1/files/list", query = mapOf("path" to "app/../secret")))
        assertEquals(400, invalid.status)
        assertEquals("INVALID_PATH", json(invalid).getString("error_code"))
    }

    @Test
    fun `public files and directory reads require all files access`() {
        val runtime = SurfaceRuntime()
        runtime.allFilesGranted = false
        val api = controller(runtime)

        val write = api.handle(
            ApiHttpRequest(
                method = "POST",
                path = "/v1/files",
                query = emptyMap(),
                headers = mapOf("content-type" to "text/plain", "x-file-name" to "note.txt"),
                body = ByteArray(0),
                remoteAddress = "127.0.0.1",
                bodyStream = java.io.ByteArrayInputStream("x".toByteArray()),
                declaredBodyBytes = 1L,
            ),
        )
        assertEquals(403, write.status)
        assertEquals("PERMISSION_REQUIRED", json(write).getString("error_code"))
        assertEquals("files_all", json(write).getString("permission"))

        runtime.managedListMissingPermission = "files_all"
        val list = api.handle(request("GET", "/v1/files/list", query = mapOf("path" to "public")))
        assertEquals(403, list.status)
        assertEquals("files_all", json(list).getString("permission"))

        runtime.allFilesGranted = true
        runtime.managedListMissingPermission = null
        val grantedWrite = api.handle(
            ApiHttpRequest(
                method = "POST",
                path = "/v1/files",
                query = emptyMap(),
                headers = mapOf("content-type" to "text/plain", "x-file-name" to "note.txt"),
                body = ByteArray(0),
                remoteAddress = "127.0.0.1",
                bodyStream = java.io.ByteArrayInputStream("x".toByteArray()),
                declaredBodyBytes = 1L,
            ),
        )
        assertEquals(200, grantedWrite.status)
        assertEquals("content://media/external/downloads/7", json(grantedWrite).getString("content_uri"))
    }

    @Test
    fun `contacts and sms endpoints expose data only when granted`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        val contacts = api.handle(request("GET", "/v1/contacts", query = mapOf("query" to "张")))
        assertEquals(200, contacts.status)
        assertEquals(
            "张三",
            json(contacts).getJSONArray("contacts").getJSONObject(0).getString("name"),
        )
        val sms = api.handle(request("GET", "/v1/sms"))
        assertEquals(200, sms.status)
        assertEquals(
            "10086",
            json(sms).getJSONArray("messages").getJSONObject(0).getString("address"),
        )

        runtime.contactsMissing = true
        val deniedContacts = api.handle(request("GET", "/v1/contacts"))
        assertEquals(403, deniedContacts.status)
        assertEquals("contacts_read", json(deniedContacts).getString("permission"))

        runtime.smsMissing = true
        val deniedSms = api.handle(request("GET", "/v1/sms"))
        assertEquals(403, deniedSms.status)
        assertEquals("sms_read", json(deniedSms).getString("permission"))
    }

    @Test
    fun `audit log never records contacts query terms or sms bodies`() {
        val runtime = SurfaceRuntime()
        val (port, _) = startServer(runtime)

        val (contactsStatus, _, _) = raw(port, "GET", "/v1/contacts?query=13800000000")
        assertEquals(200, contactsStatus)
        val (smsStatus, _, _) = raw(port, "GET", "/v1/sms")
        assertEquals(200, smsStatus)

        var auditText = ""
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline) {
            val file = File(auditRoot, ApiAuditLog.FILE_NAME)
            if (file.isFile) {
                auditText = file.readText(Charsets.UTF_8)
                if (auditText.contains("/v1/contacts")) break
            }
            Thread.sleep(50)
        }
        assertTrue(
            "审计应有 contacts 条目，实际=" + auditText.take(400),
            auditText.replace("\\/", "/").contains("/v1/contacts"),
        )
        assertFalse("审计不得记录通讯录查询号码", auditText.contains("13800000000"))
        assertFalse("审计不得记录短信正文", auditText.contains("验证码"))
    }

    @Test
    fun `media upload list download and delete flow through controller`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3)

        val upload = api.handle(
            ApiHttpRequest(
                method = "POST",
                path = "/v1/media",
                query = emptyMap(),
                headers = mapOf("content-type" to "image/jpeg", "x-file-name" to "photo.jpg"),
                body = ByteArray(0),
                remoteAddress = "127.0.0.1",
                bodyStream = java.io.ByteArrayInputStream(jpeg),
                declaredBodyBytes = jpeg.size.toLong(),
            ),
        )
        assertEquals(200, upload.status)
        assertEquals(42L, json(upload).getLong("media_id"))
        assertEquals("image/jpeg", runtime.uploadedContentType)
        assertTrue(runtime.uploadedBytes!!.contentEquals(jpeg))

        val list = api.handle(request("GET", "/v1/media", query = mapOf("limit" to "5")))
        assertEquals(200, list.status)
        assertEquals("app_written_only", json(list).getString("scope"))

        val download = api.handle(request("GET", "/v1/media/42"))
        assertEquals(200, download.status)
        assertTrue(download.stream!!.readBytes().contentEquals(jpeg))
        assertEquals(jpeg.size.toLong(), download.streamSize)

        assertEquals(404, api.handle(request("GET", "/v1/media/999")).status)
        assertEquals(200, api.handle(request("DELETE", "/v1/media/42")).status)
        assertEquals(listOf(42L), runtime.deletedMediaIds)
        assertEquals(404, api.handle(request("DELETE", "/v1/media/7")).status)
    }

    @Test
    fun `file upload accepts pdf zip image and extensionless with typed receipt`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)
        fun upload(mime: String?, name: String?, bytes: ByteArray) = api.handle(
            ApiHttpRequest(
                method = "POST",
                path = "/v1/files",
                query = emptyMap(),
                headers = mapOf(
                    "x-file-name" to name,
                    "content-type" to mime,
                ).filterValues { it != null }.mapValues { it.value!! },
                body = ByteArray(0),
                remoteAddress = "127.0.0.1",
                bodyStream = java.io.ByteArrayInputStream(bytes),
                declaredBodyBytes = bytes.size.toLong(),
            ),
        )

        val pdf = upload("application/pdf", "report.pdf", byteArrayOf(1, 2, 3))
        assertEquals(200, pdf.status)
        assertEquals("report.pdf", json(pdf).getString("display_name"))
        assertEquals("application/pdf", json(pdf).getString("mime_type"))
        assertEquals(3L, json(pdf).getLong("size_bytes"))

        assertEquals(200, upload("application/zip", "bundle.zip", byteArrayOf(4, 5)).status)
        assertTrue(runtime.uploadedFileBytes!!.contentEquals(byteArrayOf(4, 5)))
        val pngUpload = upload("image/png", "shot.png", byteArrayOf(6))
        assertEquals(200, pngUpload.status)
        assertEquals("shot.png", json(pngUpload).getString("display_name"))
        assertEquals("image/png", json(pngUpload).getString("mime_type"))
        assertEquals(1L, json(pngUpload).getLong("size_bytes"))
        val raw = upload(null, "blob", byteArrayOf(7, 8, 9, 10))
        assertEquals(200, raw.status)
        assertEquals("blob", runtime.uploadedFileName)
        assertNull(runtime.uploadedFileMime)
    }

    @Test
    fun `file upload validation and error mappings are typed`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)
        fun upload(name: String?, declared: Long, bytes: ByteArray = byteArrayOf(1)) = api.handle(
            ApiHttpRequest(
                method = "POST",
                path = "/v1/files",
                query = emptyMap(),
                headers = mapOf("x-file-name" to name).filterValues { it != null }.mapValues { it.value!! },
                body = ByteArray(0),
                remoteAddress = "127.0.0.1",
                bodyStream = java.io.ByteArrayInputStream(bytes),
                declaredBodyBytes = declared,
            ),
        )

        val noLength = upload("a.pdf", declared = 0L, bytes = ByteArray(0))
        assertEquals(400, noLength.status)
        assertEquals("INVALID_CONTENT_LENGTH", json(noLength).getString("error_code"))

        val pathName = upload("dir/a.pdf", declared = 1L)
        assertEquals(400, pathName.status)
        assertEquals("INVALID_FILE_NAME", json(pathName).getString("error_code"))

        val blankName = upload(null, declared = 1L)
        assertEquals(400, blankName.status)

        runtime.fileStub = ApiFileUploadResult(ok = false, errorCode = "TOO_LARGE", error = "超过上限")
        val tooLarge = upload("big.zip", declared = 1L)
        assertEquals(413, tooLarge.status)
        assertEquals("TOO_LARGE", json(tooLarge).getString("error_code"))

        runtime.fileStub = ApiFileUploadResult(ok = false, errorCode = "BUSY", error = "上传中")
        assertEquals(409, upload("b.zip", declared = 1L).status)

        runtime.fileStub = ApiFileUploadResult(ok = false, errorCode = "FILE_IDLE_TIMEOUT", error = "空闲超时")
        val idleTimeout = upload("c.zip", declared = 1L)
        assertEquals(408, idleTimeout.status)
        assertEquals("FILE_IDLE_TIMEOUT", json(idleTimeout).getString("error_code"))

        runtime.fileStub = ApiFileUploadResult(ok = false, errorCode = "FILE_TOTAL_TIMEOUT", error = "总时限超时")
        val totalTimeout = upload("d.zip", declared = 1L)
        assertEquals(408, totalTimeout.status)
        assertEquals("FILE_TOTAL_TIMEOUT", json(totalTimeout).getString("error_code"))
    }

    @Test
    fun `camera capture location and dialer endpoints map sealed outcomes`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        val captured = api.handle(request("POST", "/v1/camera/capture"))
        assertEquals(200, captured.status)
        assertEquals("app/capture-test.jpg", json(captured).getString("path"))
        assertEquals("image/jpeg", json(captured).getString("mime_type"))

        runtime.cameraMissing = "camera_capture"
        val deniedCapture = api.handle(request("POST", "/v1/camera/capture"))
        assertEquals(403, deniedCapture.status)
        assertEquals("camera_capture", json(deniedCapture).getString("permission"))
        runtime.cameraMissing = null

        runtime.cameraFailedMessage = "相机被占用"
        val captureFailed = api.handle(request("POST", "/v1/camera/capture"))
        assertEquals(500, captureFailed.status)
        assertEquals("CAPTURE_FAILED", json(captureFailed).getString("error_code"))
        runtime.cameraFailedMessage = null

        runtime.dialOutcome = ApiDialResult.LaunchFailed
        val dialFailed = api.handle(
            request("POST", "/v1/dialer/call", """{"number":"13800000000"}"""),
        )
        assertEquals(500, dialFailed.status)
        assertEquals("DIAL_FAILED", json(dialFailed).getString("error_code"))
        runtime.dialOutcome = ApiDialResult.Launched

        runtime.locationOutcome = ApiLocationResult.Missing("location_fine")
        val deniedLocation = api.handle(request("GET", "/v1/location"))
        assertEquals(403, deniedLocation.status)
        assertEquals("location_fine", json(deniedLocation).getString("permission"))

        runtime.locationOutcome = ApiLocationResult.Unavailable("系统定位服务未开启")
        val unavailable = api.handle(request("GET", "/v1/location"))
        assertEquals(503, unavailable.status)
        assertEquals("LOCATION_UNAVAILABLE", json(unavailable).getString("error_code"))

        runtime.locationOutcome = ApiLocationResult.Located(31.23, 121.47, 12.5f, 1796910000000L)
        val located = api.handle(request("GET", "/v1/location"))
        assertEquals(200, located.status)
        assertEquals(31.23, json(located).getDouble("latitude"), 0.0001)
        assertEquals(121.47, json(located).getDouble("longitude"), 0.0001)
        assertEquals(12.5, json(located).getDouble("accuracy_meters"), 0.001)
        assertEquals(1796910000000L, json(located).getLong("time_ms"))

        val dialed = api.handle(
            request("POST", "/v1/dialer/call", """{"number":"13800000000"}"""),
        )
        assertEquals(200, dialed.status)
        assertTrue(json(dialed).getBoolean("launched"))
        assertEquals("13800000000", runtime.lastDialNumber)

        runtime.dialOutcome = ApiDialResult.Missing("call_phone")
        val deniedDial = api.handle(
            request("POST", "/v1/dialer/call", """{"number":"13800000000"}"""),
        )
        assertEquals(403, deniedDial.status)
        assertEquals("call_phone", json(deniedDial).getString("permission"))

        runtime.dialOutcome = ApiDialResult.InvalidNumber
        val invalidDial = api.handle(
            request("POST", "/v1/dialer/call", """{"number":"abc"}"""),
        )
        assertEquals(400, invalidDial.status)
        assertEquals("INVALID_NUMBER", json(invalidDial).getString("error_code"))
    }

    @Test
    fun `notifications and screen routes map runtime states`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        val notifications = api.handle(
            request("GET", "/v1/notifications", query = mapOf("package" to "com.tencent.mm", "limit" to "10")),
        )
        assertEquals(200, notifications.status)
        assertTrue(json(notifications).getBoolean("permission_granted"))
        assertTrue(json(notifications).isNull("guidance"))
        assertEquals(0, json(notifications).getJSONArray("notifications").length())
        assertEquals("com.tencent.mm", runtime.lastNotifPackage)
        assertEquals(10, runtime.lastNotifLimit)
        val since = api.handle(
            request(
                "GET", "/v1/notifications",
                query = mapOf("since_ms" to "1796910000000", "limit" to "5"),
            ),
        )
        assertEquals(200, since.status)
        assertEquals(1796910000000L, runtime.lastNotifSince)
        assertEquals(5, runtime.lastNotifLimit)
        assertEquals(200, api.handle(request("DELETE", "/v1/notifications")).status)
        assertEquals(1, runtime.notificationsCleared)

        runtime.notificationsMissing = true
        val missing = api.handle(request("GET", "/v1/notifications"))
        assertEquals(403, missing.status)
        assertEquals("PERMISSION_REQUIRED", json(missing).getString("error_code"))
        assertEquals("notification_listener", json(missing).getString("permission"))
        assertEquals("special_settings", json(missing).getString("auth_type"))
        assertEquals(
            android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
            json(missing).getString("auth_target"),
        )
        assertTrue(json(missing).getString("hint").contains("欧宝通知读取"))

        val screen = api.handle(request("GET", "/v1/screen"))
        assertEquals(200, screen.status)
        assertTrue(json(screen).getBoolean("interactive"))

        val keepAwake = api.handle(request("POST", "/v1/screen/keep_awake", """{"enabled":true}"""))
        assertEquals(200, keepAwake.status)
        assertEquals(true, runtime.keepAwakeApplied)
        assertEquals(400, api.handle(request("POST", "/v1/screen/keep_awake", "{}")).status)

        runtime.wakeResult = ApiScreenWakeResult(
            "LOCKED_SECURITY_REQUIRED", interactive = true, keyguardLocked = true, keyguardSecure = true,
        )
        val locked = api.handle(request("POST", "/v1/screen/wake", """{"dismiss_swipe":true}"""))
        assertEquals(409, locked.status)
        assertEquals("LOCKED_SECURITY_REQUIRED", json(locked).getString("error_code"))

        runtime.wakeResult = ApiScreenWakeResult(
            "UNLOCKED", interactive = true, keyguardLocked = false, keyguardSecure = false,
        )
        val unlocked = api.handle(request("POST", "/v1/screen/wake", """{"dismiss_swipe":true}"""))
        assertEquals(200, unlocked.status)
        assertEquals("UNLOCKED", json(unlocked).getString("state"))
        assertEquals(true, runtime.wakeDismissArg)
    }

    @Test
    fun `open url reports scope rejection and read back foreground package`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        val ok = api.handle(request("POST", "/v1/actions/open_url", """{"uri":"obot://pair?mac=aa"}"""))
        assertEquals(200, ok.status)
        assertEquals("com.obot.testapp", json(ok).getString("foreground_package"))

        runtime.openUrl = ApiOpenUrlResult(ok = false, allowed = false, reason = "深链不在当前作用域允许范围")
        val rejected = api.handle(request("POST", "/v1/actions/open_url", """{"uri":"https://example.com"}"""))
        assertEquals(403, rejected.status)
        assertEquals("URL_NOT_ALLOWED", json(rejected).getString("error_code"))

        runtime.openUrl = ApiOpenUrlResult(ok = false, reason = "无法打开")
        assertEquals(400, api.handle(request("POST", "/v1/actions/open_url", """{"uri":"obot://x"}""")).status)
        assertEquals(400, api.handle(request("POST", "/v1/actions/open_url", "{}")).status)
    }

    @Test
    fun `launch action maps risk block missing app foreground mismatch and success receipts`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        runtime.executeResult = ExecutionResult(
            ok = false,
            reason = "开发测试模式禁止启动非白名单应用：com.tencent.mm",
            error = com.obot.app.agent.ActionError(
                code = com.obot.app.agent.ActionErrorCode.RISK_BLOCKED,
                message = "开发测试模式禁止启动非白名单应用：com.tencent.mm",
                retryable = false,
            ),
        )
        val blocked = api.handle(request("POST", "/v1/actions/launch", """{"package":"com.tencent.mm"}"""))
        assertEquals(403, blocked.status)
        assertEquals("RISK_BLOCKED", json(blocked).getString("error_code"))
        assertEquals("launch", json(blocked).getString("action"))

        runtime.executeResult = ExecutionResult(
            ok = false,
            reason = "无法打开目标应用：com.does.not.exist.xyz",
            error = com.obot.app.agent.ActionError(
                code = com.obot.app.agent.ActionErrorCode.LAUNCH_FAILED,
                message = "无法打开目标应用：com.does.not.exist.xyz",
                retryable = true,
            ),
        )
        val missing = api.handle(request("POST", "/v1/actions/launch", """{"package":"com.does.not.exist.xyz"}"""))
        assertEquals(400, missing.status)
        assertEquals("LAUNCH_FAILED", json(missing).getString("error_code"))

        runtime.executeResult = ExecutionResult(
            ok = false,
            reason = "已发出启动请求，但前台未进入目标应用 com.obot.testapp（当前前台：android）",
            error = com.obot.app.agent.ActionError(
                code = com.obot.app.agent.ActionErrorCode.LAUNCH_FAILED,
                message = "未进入目标应用",
                retryable = true,
            ),
            foregroundPackage = "android",
        )
        val mismatch = api.handle(request("POST", "/v1/actions/launch", """{"package":"com.obot.testapp"}"""))
        assertEquals(400, mismatch.status)
        assertEquals("LAUNCH_FAILED", json(mismatch).getString("error_code"))
        assertEquals("android", json(mismatch).getString("foreground_package"))

        runtime.executeResult = ExecutionResult(
            ok = true,
            reason = "已进入目标应用：com.obot.testapp",
            foregroundPackage = "com.obot.testapp",
        )
        val launched = api.handle(request("POST", "/v1/actions/launch", """{"package":"com.obot.testapp"}"""))
        assertEquals(200, launched.status)
        assertEquals("com.obot.testapp", json(launched).getString("foreground_package"))

        val batch = api.handle(
            request(
                "POST", "/v1/actions/batch",
                """{"steps":[{"action":"launch","package":"com.obot.testapp"}]}""",
            ),
        )
        assertEquals(200, batch.status)
        assertEquals(
            "com.obot.testapp",
            json(batch).getJSONArray("steps").getJSONObject(0).getString("foreground_package"),
        )
        runtime.executeResult = null
    }

    // ---- clipboard / memory ----

    @Test
    fun `clipboard round trip keeps text out of the audit log`() {
        val runtime = SurfaceRuntime()
        auditRoot = File.createTempFile("obot-clip-audit", "").let { file ->
            file.delete()
            File(file.parentFile, file.name + "-dir")
        }
        val audit = ApiAuditLog(auditRoot)
        val api = controller(runtime, audit = audit)

        val text = "机密剪贴板内容-t0147"
        assertEquals(200, api.handle(request("POST", "/v1/clipboard", JSONObject().put("text", text).toString())).status)
        assertEquals(listOf(text), runtime.clipboardWrites)

        val read = api.handle(request("GET", "/v1/clipboard"))
        assertEquals(200, read.status)
        assertEquals(text, json(read).getString("text"))

        val auditText = File(auditRoot, ApiAuditLog.FILE_NAME).readText(Charsets.UTF_8)
        assertFalse("审计不得记录剪贴板正文", auditText.contains(text))
        assertTrue(auditText.contains("clipboard_write"))

        assertEquals(400, api.handle(request("POST", "/v1/clipboard", "{}")).status)
        assertEquals(400, api.handle(request("POST", "/v1/clipboard", """{"text":1}""")).status)
        assertEquals(405, api.handle(request("DELETE", "/v1/clipboard")).status)
    }

    @Test
    fun `clipboard read maps busy locked timeout and unavailable to typed errors`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        // 后台读取需要聚焦且执行槽忙碌：进门闩前直接 409，不调用 runtime 读取。
        runtime.clipboardNeedsFocus = true
        runtime.busy = true
        val gateBusy = api.handle(request("GET", "/v1/clipboard"))
        assertEquals(409, gateBusy.status)
        assertEquals("BUSY", json(gateBusy).getString("error_code"))
        assertEquals(0, runtime.clipboardReadCalls)

        // 自身前台无需聚焦：即使执行槽忙碌也直接读取。
        runtime.clipboardNeedsFocus = false
        runtime.clipboard = "前台直读"
        val direct = api.handle(request("GET", "/v1/clipboard"))
        assertEquals(200, direct.status)
        assertEquals("前台直读", json(direct).getString("text"))
        assertEquals(1, runtime.clipboardReadCalls)

        runtime.busy = false
        runtime.clipboardReadResult = ApiClipboardReadResult.Busy
        val busy = api.handle(request("GET", "/v1/clipboard"))
        assertEquals(409, busy.status)
        assertEquals("BUSY", json(busy).getString("error_code"))

        runtime.clipboardReadResult = ApiClipboardReadResult.Locked
        val locked = api.handle(request("GET", "/v1/clipboard"))
        assertEquals(403, locked.status)
        assertEquals("CLIPBOARD_LOCKED", json(locked).getString("error_code"))

        runtime.clipboardReadResult = ApiClipboardReadResult.TimedOut
        val timedOut = api.handle(request("GET", "/v1/clipboard"))
        assertEquals(408, timedOut.status)
        assertEquals("CLIPBOARD_TIMEOUT", json(timedOut).getString("error_code"))
        assertFalse(json(timedOut).getBoolean("ok"))

        runtime.clipboardReadResult = ApiClipboardReadResult.Unavailable("系统拦截后台聚焦")
        val unavailable = api.handle(request("GET", "/v1/clipboard"))
        assertEquals(503, unavailable.status)
        assertEquals("CLIPBOARD_UNAVAILABLE", json(unavailable).getString("error_code"))
        assertTrue(json(unavailable).getString("error").contains("系统拦截后台聚焦"))
    }

    @Test
    fun `production clipboard foreground read handles text empty and non text directly`() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val store = LocalAgentStore(app, InMemorySecretStore())
        val runtime = StandaloneOpenApiRuntime(app, store)
        runtime.clipboardForegroundProbe = { true }
        val api = OpenApiController(runtime)

        manager.setPrimaryClip(ClipData.newPlainText("seed", "前台剪贴板正文"))
        val text = api.handle(request("GET", "/v1/clipboard"))
        assertEquals(200, text.status)
        assertEquals("前台剪贴板正文", json(text).getString("text"))

        manager.clearPrimaryClip()
        val empty = api.handle(request("GET", "/v1/clipboard"))
        assertEquals(200, empty.status)
        assertTrue("真为空且已获焦读取才返回 200 text:null", json(empty).isNull("text"))

        manager.setPrimaryClip(
            ClipData.newUri(app.contentResolver, "image", android.net.Uri.parse("content://obot.test/image/1")),
        )
        val nonText = api.handle(request("GET", "/v1/clipboard"))
        assertEquals(200, nonText.status)
        assertTrue("非纯文本获焦读取同样返回 200 text:null", json(nonText).isNull("text"))

        // 显式 text/plain 的 content URI 仍按纯文本解析，不得退化为 text:null。
        val uri = android.net.Uri.parse("content://obot.test/clip-text")
        shadowOf(app.contentResolver).registerInputStream(
            uri,
            java.io.ByteArrayInputStream("URI纯文本正文".toByteArray()),
        )
        val uriClip = ClipData(
            android.content.ClipDescription("text", arrayOf(android.content.ClipDescription.MIMETYPE_TEXT_PLAIN)),
            ClipData.Item(uri),
        )
        manager.setPrimaryClip(uriClip)
        val uriText = api.handle(request("GET", "/v1/clipboard"))
        assertEquals(200, uriText.status)
        assertEquals("URI纯文本正文", json(uriText).getString("text"))

        // text/plain URI 打不开或超长必须返回类型化失败，绝不吞错伪装为 200 text:null。
        val missingUriClip = ClipData(
            android.content.ClipDescription("text", arrayOf(android.content.ClipDescription.MIMETYPE_TEXT_PLAIN)),
            ClipData.Item(android.net.Uri.parse("content://obot.test/missing-text")),
        )
        manager.setPrimaryClip(missingUriClip)
        val unreadable = api.handle(request("GET", "/v1/clipboard"))
        assertEquals(503, unreadable.status)
        assertEquals("CLIPBOARD_UNAVAILABLE", json(unreadable).getString("error_code"))

        val bigUri = android.net.Uri.parse("content://obot.test/big-text")
        shadowOf(app.contentResolver).registerInputStream(
            bigUri,
            java.io.ByteArrayInputStream("x".repeat(ApiLimits.MAX_CLIPBOARD_CHARS + 1).toByteArray()),
        )
        val bigUriClip = ClipData(
            android.content.ClipDescription("text", arrayOf(android.content.ClipDescription.MIMETYPE_TEXT_PLAIN)),
            ClipData.Item(bigUri),
        )
        manager.setPrimaryClip(bigUriClip)
        val oversized = api.handle(request("GET", "/v1/clipboard"))
        assertEquals(503, oversized.status)
        assertEquals("CLIPBOARD_UNAVAILABLE", json(oversized).getString("error_code"))
        assertTrue(json(oversized).getString("error").contains("上限"))
    }

    @Test
    fun `production default locked probe rejects clipboard read without launching transient`() {
        StandaloneAgentHost.resetForTest()
        val app = RuntimeEnvironment.getApplication()
        val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val keyguard = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val api = OpenApiController(
            StandaloneOpenApiRuntime(app, LocalAgentStore(app, InMemorySecretStore())),
        )
        try {
            shadowOf(power).setIsInteractive(true)
            shadowOf(keyguard).setKeyguardLocked(true)
            shadowOf(keyguard).setIsKeyguardSecure(true)
            val locked = api.handle(request("GET", "/v1/clipboard"))
            assertEquals(403, locked.status)
            assertEquals("CLIPBOARD_LOCKED", json(locked).getString("error_code"))
            assertNull("锁屏不得拉起瞬态读取页", shadowOf(app).nextStartedActivity)

            shadowOf(keyguard).setKeyguardLocked(false)
            shadowOf(power).setIsInteractive(false)
            val off = api.handle(request("GET", "/v1/clipboard"))
            assertEquals(403, off.status)
            assertEquals("CLIPBOARD_LOCKED", json(off).getString("error_code"))
            assertNull("息屏不得拉起瞬态读取页", shadowOf(app).nextStartedActivity)
        } finally {
            StandaloneAgentHost.resetForTest()
        }
    }

    @Test
    fun `production default foreground probe decides direct read versus transient read`() {
        StandaloneAgentHost.resetForTest()
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("seed", "默认判定正文"))
        val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val keyguard = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        shadowOf(power).setIsInteractive(true)
        shadowOf(keyguard).setKeyguardLocked(false)
        shadowOf(keyguard).setIsKeyguardSecure(false)
        val api = OpenApiController(
            StandaloneOpenApiRuntime(app, LocalAgentStore(app, InMemorySecretStore())),
        )
        val serviceController = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = serviceController.get()
        var foregroundPackage = AgentPackages.SELF_APP
        val executor = Executors.newSingleThreadExecutor()
        try {
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            shadowOf(Looper.getMainLooper()).idle()
            service.observedWindowsHook = {
                listOf(
                    ObservedWindow(
                        type = AccessibilityWindowInfo.TYPE_APPLICATION,
                        isActive = true,
                        packageName = foregroundPackage,
                        nodes = emptyList(),
                    ),
                )
            }

            // 自身前台：生产判定直接读取，不拉起瞬态页。
            val direct = api.handle(request("GET", "/v1/clipboard"))
            assertEquals(200, direct.status)
            assertEquals("默认判定正文", json(direct).getString("text"))
            assertNull("自身前台直读不得拉起瞬态页", shadowOf(app).nextStartedActivity)

            // 切换到第三方前台：生产判定走后台瞬态聚焦读取。
            foregroundPackage = AgentPackages.TEST_APP
            val future = executor.submit(java.util.concurrent.Callable {
                api.handle(request("GET", "/v1/clipboard"))
            })
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            var started: Intent? = null
            while (started == null && System.nanoTime() < deadline) {
                started = shadowOf(app).nextStartedActivity
                if (started == null) Thread.sleep(5)
            }
            val intent = requireNotNull(started) { "第三方前台时后台读取必须拉起瞬态页" }
            val activity = Robolectric.buildActivity(
                com.obot.app.input.TransientClipboardActivity::class.java,
                intent,
            ).create().resume()
            activity.get().onWindowFocusChanged(true)
            activity.destroy()
            val background = future.get(2, TimeUnit.SECONDS)
            assertEquals(200, background.status)
            assertEquals("默认判定正文", json(background).getString("text"))
        } finally {
            executor.shutdownNow()
            service.observedWindowsHook = null
            service.stopSharing()
            serviceController.destroy()
            shadowOf(Looper.getMainLooper()).idle()
            StandaloneAgentHost.resetForTest()
        }
    }

    @Test
    fun `production background clipboard read owns host slot is busy-first and releases after`() {
        StandaloneAgentHost.resetForTest()
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val store = LocalAgentStore(app, InMemorySecretStore())
        val runtime = StandaloneOpenApiRuntime(app, store)
        runtime.clipboardForegroundProbe = { false }
        runtime.clipboardLockedProbe = { false }
        var readerCalls = 0
        var sawBusyInsideReader = false
        runtime.clipboardFocusReaderFactory = { _ ->
            object : ClipboardFocusReader {
                override fun readWithFocus(
                    stop: com.obot.app.agent.HardStopController?,
                ): ClipboardFocusReadResult {
                    readerCalls++
                    sawBusyInsideReader = StandaloneAgentHost.isExecutionBusy()
                    return ClipboardFocusReadResult.Read("后台聚焦正文")
                }
            }
        }
        try {
            val api = OpenApiController(runtime)
            val first = api.handle(request("GET", "/v1/clipboard"))
            assertEquals(200, first.status)
            assertEquals("后台聚焦正文", json(first).getString("text"))
            assertEquals(1, readerCalls)
            assertTrue("后台聚焦读取期间必须占用宿主执行槽", sawBusyInsideReader)
            assertFalse("读取结束必须释放宿主执行槽", StandaloneAgentHost.isExecutionBusy())

            // 忙碌优先：真实原子动作在途时后台读取回 409 BUSY，不启动聚焦读取。
            val worker = Thread {
                StandaloneAgentHost.executeAtomicAction(AgentAction.Wait(5_000), riskGuardEnabled = false)
            }
            worker.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!StandaloneAgentHost.isExecutionBusy() && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue(StandaloneAgentHost.isExecutionBusy())
            val busy = api.handle(request("GET", "/v1/clipboard"))
            assertEquals(409, busy.status)
            assertEquals("BUSY", json(busy).getString("error_code"))
            assertEquals("忙碌时不得调用聚焦读取器", 1, readerCalls)

            // 前台直读不抢占执行槽：原子动作在途仍可直接读取自身前台剪贴板。
            runtime.clipboardForegroundProbe = { true }
            manager.setPrimaryClip(ClipData.newPlainText("seed", "前台直读不阻塞"))
            val direct = api.handle(request("GET", "/v1/clipboard"))
            assertEquals(200, direct.status)
            assertEquals("前台直读不阻塞", json(direct).getString("text"))
            assertEquals(1, readerCalls)
            StandaloneAgentHost.hardStop()
            worker.join(3_000)
            assertFalse(worker.isAlive)

            // 锁屏前置判定：不拉起聚焦读取器，明确返回 Locked。
            runtime.clipboardForegroundProbe = { false }
            runtime.clipboardLockedProbe = { true }
            assertEquals(ApiClipboardReadResult.Locked, runtime.clipboardRead())
            assertEquals(1, readerCalls)

            runtime.clipboardLockedProbe = { false }
            runtime.clipboardFocusReaderFactory = { _ ->
                object : ClipboardFocusReader {
                    override fun readWithFocus(
                        stop: com.obot.app.agent.HardStopController?,
                    ): ClipboardFocusReadResult = ClipboardFocusReadResult.TimedOut
                }
            }
            assertEquals(ApiClipboardReadResult.TimedOut, runtime.clipboardRead())

            runtime.clipboardFocusReaderFactory = { _ ->
                object : ClipboardFocusReader {
                    override fun readWithFocus(
                        stop: com.obot.app.agent.HardStopController?,
                    ): ClipboardFocusReadResult = ClipboardFocusReadResult.Failed("系统拦截聚焦窗口")
                }
            }
            assertEquals(ApiClipboardReadResult.Unavailable("系统拦截聚焦窗口"), runtime.clipboardRead())
        } finally {
            StandaloneAgentHost.resetForTest()
        }
    }

    @Test
    fun `hard stop cancels background clipboard read and keeps host slot until cleanup returns`() {
        StandaloneAgentHost.resetForTest()
        val app = RuntimeEnvironment.getApplication()
        val store = LocalAgentStore(app, InMemorySecretStore())
        val runtime = StandaloneOpenApiRuntime(app, store)
        runtime.clipboardForegroundProbe = { false }
        runtime.clipboardLockedProbe = { false }
        val entered = CountDownLatch(1)
        val stopSeen = CountDownLatch(1)
        val allowReturn = CountDownLatch(1)
        runtime.clipboardFocusReaderFactory = { _ ->
            object : ClipboardFocusReader {
                override fun readWithFocus(
                    stop: com.obot.app.agent.HardStopController?,
                ): ClipboardFocusReadResult {
                    stop?.register { stopSeen.countDown() }
                    entered.countDown()
                    allowReturn.await(2, TimeUnit.SECONDS)
                    return ClipboardFocusReadResult.Failed("已停止")
                }
            }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit(java.util.concurrent.Callable {
                runtime.clipboardRead()
            })
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            StandaloneAgentHost.hardStop()
            assertTrue(stopSeen.await(2, TimeUnit.SECONDS))
            assertTrue(
                "读取清理返回前宿主槽不得被急停提前清空",
                StandaloneAgentHost.isExecutionBusy(),
            )
            allowReturn.countDown()
            assertEquals(ApiClipboardReadResult.Unavailable("已停止"), future.get(2, TimeUnit.SECONDS))
            assertFalse(StandaloneAgentHost.isExecutionBusy())
        } finally {
            allowReturn.countDown()
            executor.shutdownNow()
            StandaloneAgentHost.resetForTest()
        }
    }

    @Test
    fun `production background clipboard read completes through real transient activity`() {
        StandaloneAgentHost.resetForTest()
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("seed", "真实瞬态聚焦正文"))
        val store = LocalAgentStore(app, InMemorySecretStore())
        val runtime = StandaloneOpenApiRuntime(app, store)
        runtime.clipboardForegroundProbe = { false }
        runtime.clipboardLockedProbe = { false }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit(java.util.concurrent.Callable {
                runtime.clipboardRead()
            })
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            var started: Intent? = null
            while (started == null && System.nanoTime() < deadline) {
                started = shadowOf(app).nextStartedActivity
                if (started == null) Thread.sleep(5)
            }
            val intent = requireNotNull(started) { "生产后台读取应拉起瞬态剪贴板页" }
            val controller = Robolectric.buildActivity(
                com.obot.app.input.TransientClipboardActivity::class.java,
                intent,
            ).create().resume()
            controller.get().onWindowFocusChanged(true)
            controller.destroy()
            assertEquals(
                ApiClipboardReadResult.Read("真实瞬态聚焦正文"),
                future.get(2, TimeUnit.SECONDS),
            )
            assertFalse(StandaloneAgentHost.isExecutionBusy())
        } finally {
            executor.shutdownNow()
            StandaloneAgentHost.resetForTest()
        }
    }

    @Test
    fun `memory put get delete round trips and rejects empty or oversized input`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        assertEquals(200, api.handle(request("PUT", "/v1/memory", """{"key":"城市","value":"杭州"}""")).status)
        assertEquals("杭州", json(api.handle(request("GET", "/v1/memory"))).getJSONObject("memory").getString("城市"))
        assertEquals(
            true,
            json(api.handle(request("DELETE", "/v1/memory", query = mapOf("key" to "城市")))).getBoolean("deleted"),
        )
        assertFalse(json(api.handle(request("GET", "/v1/memory"))).getJSONObject("memory").has("城市"))

        assertEquals(400, api.handle(request("PUT", "/v1/memory", """{"key":"","value":"v"}""")).status)
        assertEquals(400, api.handle(request("DELETE", "/v1/memory")).status)
        assertEquals(
            400,
            api.handle(
                request("PUT", "/v1/memory", JSONObject().put("key", "k").put("value", "x".repeat(ApiMemoryPolicy.MAX_VALUE_CHARS + 1)).toString()),
            ).status,
        )
        assertEquals(405, api.handle(request("POST", "/v1/memory", "{}")).status)
    }

    @Test
    fun `memory entry cap is enforced before the store is touched`() {
        val runtime = SurfaceRuntime()
        repeat(ApiMemoryPolicy.MAX_ENTRIES) { runtime.memory["k$it"] = "v" }
        val api = controller(runtime)
        val overflow = api.handle(request("PUT", "/v1/memory", """{"key":"新键","value":"v"}"""))
        assertEquals(400, overflow.status)
        // 覆盖已有键不受条目上限影响。
        assertEquals(200, api.handle(request("PUT", "/v1/memory", """{"key":"k0","value":"新值"}""")).status)
    }

    // ---- settings ----

    @Test
    fun `settings validates new fields and refuses bridge voice source mode`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        val bad = api.handle(request("PATCH", "/v1/settings", """{"pointer_policy":"magic"}"""))
        assertEquals(400, bad.status)
        assertEquals("auto", runtime.pointer)
        assertEquals("auto", json(api.handle(request("GET", "/v1/settings"))).getJSONObject("settings").getString("pointer_policy"))

        assertEquals(400, api.handle(request("PATCH", "/v1/settings", """{"theme_mode":"sepia"}""")).status)
        assertEquals(400, api.handle(request("PATCH", "/v1/settings", """{"api_enabled":"yes"}""")).status)
        assertEquals(400, api.handle(request("PATCH", "/v1/settings", """{"voice_source_mode":"LOUD"}""")).status)
        assertEquals(400, api.handle(request("PATCH", "/v1/settings", """{"api_port":80}""")).status)

        val ok = api.handle(
            request(
                "PATCH", "/v1/settings",
                """{"pointer_policy":"ble_abs","theme_mode":"dark","voice_source_mode":"PHONE"}""",
            ),
        )
        assertEquals(200, ok.status)
        val settings = json(ok).getJSONObject("settings")
        assertEquals("ble_abs", settings.getString("pointer_policy"))
        assertEquals("dark", settings.getString("theme_mode"))
        assertEquals("PHONE", settings.getString("voice_source_mode"))
        assertEquals(1, runtime.voiceApplied)
    }

    @Test
    fun `settings api port and disable defer listener sync until after the response`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        val newPort = freePort()
        val portChange = api.handle(request("PATCH", "/v1/settings", """{"api_port":$newPort}"""))
        assertEquals(200, portChange.status)
        assertEquals(newPort, runtime.config.apiPort)
        assertEquals("listener sync must wait for response flush", 0, runtime.listenerSyncs)
        assertNull(api.handle(request("GET", "/v1/health")).afterSend)
        requireNotNull(portChange.afterSend).invoke()
        assertEquals(1, runtime.listenerSyncs)

        val disabled = api.handle(request("PATCH", "/v1/settings", """{"api_enabled":false}"""))
        assertEquals(200, disabled.status)
        assertFalse(runtime.config.apiEnabled)
        requireNotNull(disabled.afterSend).invoke()
        assertEquals(2, runtime.listenerSyncs)
    }

    // ---- backup ----

    @Test
    fun `backup export requires a passphrase and import rejects wrong passphrase without mutating state`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        assertEquals(400, api.handle(request("POST", "/v1/backup/export", """{"passphrase":"short"}""")).status)
        val exported = api.handle(request("POST", "/v1/backup/export", """{"passphrase":"correct-horse-battery"}"""))
        assertEquals(200, exported.status)
        assertEquals(runtime.backupExport, json(exported).getString("backup"))

        val imported = api.handle(
            request(
                "POST", "/v1/backup/import",
                JSONObject().put("backup", runtime.backupExport).put("passphrase", "correct-horse-battery").toString(),
            ),
        )
        assertEquals(200, imported.status)
        assertTrue(json(imported).getBoolean("imported"))

        runtime.importResult = ApiBackupImportResult.REJECTED
        val wrong = api.handle(
            request(
                "POST", "/v1/backup/import",
                JSONObject().put("backup", runtime.backupExport).put("passphrase", "wrong-passphrase-1").toString(),
            ),
        )
        assertEquals(400, wrong.status)
        assertEquals("BACKUP_REJECTED", json(wrong).getString("error_code"))
        assertFalse(json(api.handle(request("GET", "/v1/memory"))).getJSONObject("memory").has("导入"))
    }

    // ---- voice ----

    @Test
    fun `voice listen and transcript work in standalone and are typed 501 in bridge`() {
        val runtime = SurfaceRuntime()
        runtime.transcript = ApiVoiceTranscript(text = "上一轮", final = true, atMs = 5L)
        val standalone = controller(runtime)

        val transcript = standalone.handle(request("GET", "/v1/voice/transcript"))
        assertEquals(200, transcript.status)
        assertEquals("上一轮", json(transcript).getString("transcript"))
        assertTrue(json(transcript).getBoolean("final"))

        val listen = standalone.handle(request("POST", "/v1/voice/listen", """{"timeout_ms":2500}"""))
        assertEquals(200, listen.status)
        assertEquals("打开设置", json(listen).getString("transcript"))
        assertTrue(json(listen).getBoolean("final"))
        assertEquals(2500L, runtime.lastListenTimeout)

        runtime.listenResult = ApiVoiceListenResult.Completed(ApiVoiceTranscript(timedOut = true))
        val timeout = standalone.handle(request("POST", "/v1/voice/listen"))
        assertEquals(200, timeout.status)
        assertTrue(json(timeout).getBoolean("timed_out"))
        assertEquals(ApiLimits.DEFAULT_VOICE_LISTEN_TIMEOUT_MS.toLong(), runtime.lastListenTimeout)
    }

    @Test
    fun `minimal mode blocks voice tasks models and wake routes but exempts global stop and keeps route validation`() {
        val runtime = SurfaceRuntime()
        runtime.minimalMode = true
        val minimal = controller(runtime)
        listOf(
            "POST" to "/v1/tasks",
            "GET" to "/v1/tasks",
            "GET" to "/v1/tasks/current",
            "GET" to "/v1/tasks/api-1",
            "POST" to "/v1/tasks/api-1/reply",
            "POST" to "/v1/tasks/api-1/stop",
            "GET" to "/v1/vlm-profiles",
            "POST" to "/v1/vlm-profiles",
            "DELETE" to "/v1/vlm-profiles/p1",
            "POST" to "/v1/vlm-profiles/p1/activate",
            "POST" to "/v1/vlm-profiles/p1/probe",
            "GET" to "/v1/wake-words",
            "POST" to "/v1/wake-words/select",
            "POST" to "/v1/voice/listen",
            "GET" to "/v1/voice/transcript",
        ).forEach { (method, path) ->
            val blocked = minimal.handle(request(method, path, if (method == "POST") "{}" else ""))
            assertEquals("$method $path", 501, blocked.status)
            assertEquals("UNSUPPORTED_IN_MINIMAL_MODE", json(blocked).getString("error_code"))
        }
        // 极简模式 501 拦截后不得拉起收音或暴露转录。
        assertEquals(0L, runtime.lastListenTimeout)

        // 全局急停与只读/原子基础能力保持可用。
        assertEquals(200, minimal.handle(request("POST", "/v1/tasks/stop")).status)
        listOf(
            request("GET", "/v1/health"),
            request("GET", "/v1/device"),
            request("GET", "/v1/settings"),
            request("GET", "/v1/readiness"),
            request("GET", "/v1/observation"),
        ).forEach { route ->
            assertEquals("${route.method} ${route.path}", 200, minimal.handle(route).status)
        }

        // 未知路径/不支持方法优先 404/405，不得被极简门禁误报 501。
        assertEquals(404, minimal.handle(request("GET", "/v1/unknown")).status)
        assertEquals(404, minimal.handle(request("GET", "/v1/voice/unknown")).status)
        assertEquals(404, minimal.handle(request("GET", "/v1/runtime-logs/clear")).status)
        assertEquals(405, minimal.handle(request("GET", "/v1/voice/listen")).status)
        assertEquals(405, minimal.handle(request("GET", "/v1/tasks/stop")).status)
        assertEquals(405, minimal.handle(request("PUT", "/v1/health")).status)

        runtime.minimalMode = false
        assertEquals(200, minimal.handle(request("GET", "/v1/voice/transcript")).status)
        assertTrue(json(minimal.handle(request("GET", "/v1/health"))).getBoolean("minimal_mode") == false)
    }

    @Test
    fun `minimal mode exposes explicit minimal mode flag on health device settings and readiness`() {
        val runtime = SurfaceRuntime()
        runtime.minimalMode = true
        val api = controller(runtime)
        listOf("/v1/health", "/v1/device", "/v1/settings", "/v1/readiness").forEach { path ->
            val body = json(api.handle(request("GET", path)))
            assertTrue("$path 缺失 minimal_mode", body.has("minimal_mode"))
            assertTrue("$path minimal_mode 应为 true", body.getBoolean("minimal_mode"))
        }
        assertTrue(
            json(api.handle(request("GET", "/v1/device"))).getJSONObject("device").getBoolean("minimal_mode"),
        )
        assertTrue(
            json(api.handle(request("GET", "/v1/settings"))).getJSONObject("settings").getBoolean("minimal_mode"),
        )
        runtime.minimalMode = false
        listOf("/v1/health", "/v1/device", "/v1/settings", "/v1/readiness").forEach { path ->
            assertFalse("$path minimal_mode 应为 false", json(api.handle(request("GET", path))).getBoolean("minimal_mode"))
        }
        assertFalse(
            json(api.handle(request("GET", "/v1/device"))).getJSONObject("device").getBoolean("minimal_mode"),
        )
        assertFalse(
            json(api.handle(request("GET", "/v1/settings"))).getJSONObject("settings").getBoolean("minimal_mode"),
        )
        // 非极简模式其他受限端点保持可用。
        assertEquals(200, api.handle(request("GET", "/v1/voice/transcript")).status)
        assertEquals(200, api.handle(request("GET", "/v1/vlm-profiles")).status)
    }

    @Test
    fun `full mode voice listen validates timeout_ms and reports busy or start failure explicitly`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)
        listOf(
            """{"timeout_ms":999}""",
            """{"timeout_ms":15001}""",
            """{"timeout_ms":"8000"}""",
            """{"timeout_ms":true}""",
            """{"timeout_ms":8000.5}""",
            """{"timeout_ms":null}""",
            """{"timeout_ms":{}}""",
        ).forEach { body ->
            val response = api.handle(request("POST", "/v1/voice/listen", body))
            assertEquals("body=$body", 400, response.status)
            assertFalse(json(response).getBoolean("ok"))
        }
        assertEquals(0L, runtime.lastListenTimeout)

        // 边界合法值透传原值，不再静默钳制。
        assertEquals(200, api.handle(request("POST", "/v1/voice/listen", """{"timeout_ms":1000}""")).status)
        assertEquals(1000L, runtime.lastListenTimeout)
        assertEquals(200, api.handle(request("POST", "/v1/voice/listen", """{"timeout_ms":15000}""")).status)
        assertEquals(15000L, runtime.lastListenTimeout)
        assertEquals(200, api.handle(request("POST", "/v1/voice/listen")).status)
        assertEquals(ApiLimits.DEFAULT_VOICE_LISTEN_TIMEOUT_MS.toLong(), runtime.lastListenTimeout)

        runtime.listenResult = ApiVoiceListenResult.Busy
        val busy = api.handle(request("POST", "/v1/voice/listen"))
        assertEquals(409, busy.status)
        assertEquals("VOICE_LISTEN_BUSY", json(busy).getString("error_code"))
        assertFalse(json(busy).optBoolean("timed_out", false))

        runtime.listenResult = ApiVoiceListenResult.StartFailed
        val failed = api.handle(request("POST", "/v1/voice/listen"))
        assertEquals(503, failed.status)
        assertEquals("VOICE_LISTEN_FAILED", json(failed).getString("error_code"))
        assertFalse(json(failed).optBoolean("timed_out", false))
    }

    @Test
    fun `minimal mode global stop returns 200 during in-flight wait batch or gesture and frees slot`() {
        val cases = listOf(
            "wait" to request("POST", "/v1/actions/wait", """{"ms":3000}"""),
            "batch" to request(
                "POST",
                "/v1/actions/batch",
                """{"steps":[{"action":"wait","ms":3000}]}""",
            ),
            "gesture" to request("POST", "/v1/actions/tap", """{"x":10,"y":20}"""),
        )
        val pool = Executors.newSingleThreadExecutor()
        try {
            cases.forEach { (label, inFlightRequest) ->
                val runtime = SurfaceRuntime()
                runtime.minimalMode = true
                val api = controller(runtime)
                val started = CountDownLatch(1)
                val release = CountDownLatch(1)
                runtime.executeHook = { _ ->
                    started.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    ExecutionResult(true, "已执行")
                }
                val future = pool.submit<ApiHttpResponse> { api.handle(inFlightRequest) }
                assertTrue("$label 应占槽执行", started.await(5, TimeUnit.SECONDS))
                assertEquals("$label 占槽时并发动作应 409", 409, api.handle(request("POST", "/v1/actions/back")).status)

                val stopped = api.handle(request("POST", "/v1/tasks/stop"))
                assertEquals("$label 在途时极简急停应 200", 200, stopped.status)
                assertEquals("$label 急停应触发 runtime.stopAll 一次", 1, runtime.stopCalls)

                release.countDown()
                assertEquals(200, future.get(5, TimeUnit.SECONDS).status)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `voice transcript outcomes map to explicit api listen results`() {
        val captured = voiceListenResultOf(
            com.obot.app.agent.VoiceTranscriptOutcome.Captured(
                com.obot.app.agent.VoiceTranscriptRecord("打开设置", 9L),
            ),
        ) as ApiVoiceListenResult.Completed
        assertEquals("打开设置", captured.transcript.text)
        assertTrue(captured.transcript.final)
        assertEquals(9L, captured.transcript.atMs)
        assertFalse(captured.transcript.timedOut)

        val timedOut = voiceListenResultOf(com.obot.app.agent.VoiceTranscriptOutcome.TimedOut) as ApiVoiceListenResult.Completed
        assertTrue(timedOut.transcript.timedOut)
        assertFalse(timedOut.transcript.final)

        assertEquals(ApiVoiceListenResult.Busy, voiceListenResultOf(com.obot.app.agent.VoiceTranscriptOutcome.Busy))
        assertEquals(
            ApiVoiceListenResult.StartFailed,
            voiceListenResultOf(com.obot.app.agent.VoiceTranscriptOutcome.StartFailed),
        )
        assertEquals(
            ApiVoiceListenResult.StartFailed,
            voiceListenResultOf(com.obot.app.agent.VoiceTranscriptOutcome.Interrupted),
        )
    }

    @Test
    fun `minimal mode stop prevents old batch from running later steps after gate ownership moves`() {
        val runtime = SurfaceRuntime()
        runtime.minimalMode = true
        val api = controller(runtime)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        runtime.executeHook = { _ ->
            if (calls.incrementAndGet() == 1) {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            ExecutionResult(true, "已执行")
        }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val oldFuture = pool.submit<ApiHttpResponse> {
                api.handle(
                    request(
                        "POST",
                        "/v1/actions/batch",
                        """{"steps":[{"action":"wait","ms":1000},{"action":"wait","ms":1000}],"include_observation":false}""",
                    ),
                )
            }
            assertTrue("批次首步应占槽执行", started.await(5, TimeUnit.SECONDS))
            assertEquals(200, api.handle(request("POST", "/v1/tasks/stop")).status)
            release.countDown()
            val oldResponse = oldFuture.get(5, TimeUnit.SECONDS)
            assertEquals("旧批次不得继续执行后续步骤", 1, calls.get())
            assertEquals("STOPPED", json(oldResponse).getString("error_code"))
            assertEquals(1, json(oldResponse).getInt("stopped_at_index"))
            assertEquals(200, api.handle(request("POST", "/v1/actions/wait", """{"ms":100}""")).status)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `minimal mode emergency stop releases gate and stale atomic exit never releases replacement slot`() {
        val runtime = SurfaceRuntime()
        runtime.minimalMode = true
        val api = controller(runtime)
        val startedA = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val startedB = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        runtime.executeHook = { _ ->
            when (calls.incrementAndGet()) {
                1 -> {
                    runtime.busy = true
                    startedA.countDown()
                    releaseA.await(5, TimeUnit.SECONDS)
                    runtime.busy = false
                    ExecutionResult(
                        ok = false,
                        reason = "已停止",
                        error = com.obot.app.agent.ActionError(
                            com.obot.app.agent.ActionErrorCode.EXECUTION_ABORTED,
                            "已停止",
                            retryable = false,
                        ),
                    )
                }
                2 -> {
                    runtime.busy = true
                    startedB.countDown()
                    releaseB.await(5, TimeUnit.SECONDS)
                    runtime.busy = false
                    ExecutionResult(true, "已执行")
                }
                else -> ExecutionResult(true, "已执行")
            }
        }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
        try {
            val inFlightA = pool.submit<ApiHttpResponse> {
                api.handle(request("POST", "/v1/actions/wait", """{"ms":5000}"""))
            }
            assertTrue("旧等待动作应占槽执行", startedA.await(5, TimeUnit.SECONDS))
            assertEquals(409, api.handle(request("POST", "/v1/actions/back")).status)

            val stopped = api.handle(request("POST", "/v1/tasks/stop"))
            assertEquals(200, stopped.status)
            assertTrue(json(stopped).getBoolean("stopped"))

            val inFlightB = pool.submit<ApiHttpResponse> {
                api.handle(request("POST", "/v1/actions/back"))
            }
            assertTrue("急停后新原子动作应立即占槽", startedB.await(5, TimeUnit.SECONDS))

            // 旧动作延迟退出：其 finally 绝不能释放新动作仍持有的执行槽。
            releaseA.countDown()
            inFlightA.get(5, TimeUnit.SECONDS)
            val third = api.handle(request("POST", "/v1/actions/back"))
            assertEquals(409, third.status)
            assertEquals("BUSY", json(third).getString("error_code"))

            releaseB.countDown()
            assertEquals(200, inFlightB.get(5, TimeUnit.SECONDS).status)
            assertEquals(200, api.handle(request("POST", "/v1/actions/back")).status)
        } finally {
            releaseA.countDown()
            releaseB.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `media list and download return structured missing permission instead of 404`() {
        val runtime = SurfaceRuntime()
        runtime.mediaListMissingPermission = "media_images"
        runtime.mediaDownloadMissingPermission = "media_images"
        val api = controller(runtime)

        val list = api.handle(request("GET", "/v1/media"))
        assertEquals(403, list.status)
        val listJson = json(list)
        assertEquals("PERMISSION_REQUIRED", listJson.getString("error_code"))
        assertEquals("media_images", listJson.getString("permission"))
        assertEquals("media_list", listJson.getString("capability"))
        assertFalse(listJson.getBoolean("granted"))
        assertEquals("runtime_dialog", listJson.getString("auth_type"))
        assertTrue(listJson.getString("hint").isNotBlank())

        val download = api.handle(request("GET", "/v1/media/42"))
        assertEquals(403, download.status)
        assertEquals("media_images", json(download).getString("permission"))

        // 真不存在仍回 404，不与缺权混淆。
        runtime.mediaDownloadMissingPermission = null
        assertEquals(404, api.handle(request("GET", "/v1/media/999")).status)
    }

    @Test
    fun `permission status and request endpoints follow scheme A outcomes`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        val status = api.handle(request("GET", "/v1/permissions"))
        assertEquals(200, status.status)
        val permissions = json(status).getJSONArray("permissions")
        assertEquals(1, permissions.length())
        assertEquals("media_images", permissions.getJSONObject(0).getString("id"))

        val launched = api.handle(
            request("POST", "/v1/permissions/request", """{"permission":"media_images"}"""),
        )
        assertEquals(200, launched.status)
        assertEquals("media_images", runtime.lastPermissionRequestId)
        assertTrue(json(launched).getBoolean("launched"))
        assertFalse(json(launched).getBoolean("granted"))

        runtime.permissionRequestOutcome = ApiPermissionRequestOutcome.AlreadyGranted
        val granted = api.handle(
            request("POST", "/v1/permissions/request", """{"permission":"media_images"}"""),
        )
        assertEquals(200, granted.status)
        assertTrue(json(granted).getBoolean("granted"))
        assertFalse(json(granted).getBoolean("launched"))

        val unknown = api.handle(
            request("POST", "/v1/permissions/request", """{"permission":"nope"}"""),
        )
        assertEquals(400, unknown.status)
        assertEquals("UNKNOWN_PERMISSION", json(unknown).getString("error_code"))

        val missingField = api.handle(request("POST", "/v1/permissions/request", """{}"""))
        assertEquals(400, missingField.status)
    }

    @Test
    fun `standalone keeps every new route available`() {
        val runtime = SurfaceRuntime()
        val bridge = controller(runtime)
        listOf(
            request("GET", "/v1/screenshot"),
            request("GET", "/v1/apps"),
            request("GET", "/v1/readiness"),
            request("GET", "/v1/audit"),
            request("GET", "/v1/device"),
            request("GET", "/v1/clipboard"),
            request("GET", "/v1/memory"),
            request("POST", "/v1/actions/wait", """{"ms":100}"""),
        ).forEach { route ->
            assertTrue("${route.method} ${route.path} -> ${bridge.handle(route).status}", bridge.handle(route).status in 200..299)
        }
    }

    @Test
    fun `runtime log delete returns 409 while an atomic action holds the gate`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)
        runtime.busy = true
        val blocked = api.handle(request("DELETE", "/v1/runtime-logs"))
        assertEquals(409, blocked.status)
        assertEquals("BUSY", json(blocked).getString("error_code"))
        assertEquals(0, runtime.clearLogs)
    }

    @Test
    fun `API clear removes persisted runtime logs and screenshots and resets usage`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val store = com.obot.app.agent.LocalAgentStore(app, com.obot.app.agent.InMemorySecretStore())
        val runtime = StandaloneOpenApiRuntime(app, store)
        val logs = com.obot.app.agent.StandaloneAgentHost.runtimeLogStore(app, store)
        val id = logs.beginTask("example", "fixture", "", 123)
        logs.finishTask(id, com.obot.app.agent.RunResult("finished", 1), com.obot.app.agent.RuntimeStepSnapshot(), 124)
        logs.awaitIdle()
        File(logs.root.resolve(id), com.obot.app.agent.RuntimeLogStore.stepFileName(1)).writeBytes(byteArrayOf(1, 2, 3))
        val api = OpenApiController(runtime)
        val detail = "/v1/runtime-logs/$id"
        val screenshot = "$detail/screenshots/1"
        assertEquals(200, api.handle(request("GET", detail)).status)
        assertEquals(200, api.handle(request("GET", screenshot)).status)

        assertEquals(200, api.handle(request("DELETE", "/v1/runtime-logs")).status)
        assertEquals(404, api.handle(request("GET", detail)).status)
        assertEquals(404, api.handle(request("GET", screenshot)).status)
        val summary = json(api.handle(request("GET", "/v1/runtime-logs")))
        assertEquals(0, summary.getJSONArray("tasks").length())
        assertEquals(0L, summary.getLong("used_bytes"))
    }

    @Test
    fun `production runtime exposes device snapshot and rejects screenshot without accessibility`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val store = com.obot.app.agent.LocalAgentStore(
            app,
            com.obot.app.agent.InMemorySecretStore(),
        )
        val runtime = StandaloneOpenApiRuntime(app, store)
        val device = runtime.deviceJson()
        assertTrue(device.getString("model").isNotBlank())
        assertTrue(device.getString("android_version").isNotBlank())
        assertTrue(device.getInt("screen_width") > 0)
        assertTrue(device.getInt("screen_height") > 0)
        assertTrue(
            device.isNull("battery_percent") ||
                device.getInt("battery_percent") in 0..100,
        )
        assertTrue(device.isNull("charging") || device.get("charging") is Boolean)

        // 无无障碍实例时生产实现必须返回类型化失败，而不是伪造图像。
        assertTrue(runtime.captureScreenshot(480, 78) is ApiScreenshot.Failed)
    }

    @Test
    fun `concurrent LAN memory writes share the last entry slot`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val store = com.obot.app.agent.LocalAgentStore(app, com.obot.app.agent.InMemorySecretStore())
        repeat(ApiMemoryPolicy.MAX_ENTRIES - 1) { store.putMemory("fixture-$it", "value") }
        val api = OpenApiController(StandaloneOpenApiRuntime(app, store))
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        val ready = java.util.concurrent.CyclicBarrier(2)
        try {
            val writes = listOf("left", "right").map { key ->
                workers.submit<Int> {
                    ready.await(3, java.util.concurrent.TimeUnit.SECONDS)
                    api.handle(request("PUT", "/v1/memory", """{"key":"$key","value":"value"}""")).status
                }
            }
            assertEquals(listOf(200, 400), writes.map { it.get(3, java.util.concurrent.TimeUnit.SECONDS) }.sorted())
            assertEquals(ApiMemoryPolicy.MAX_ENTRIES, store.loadMemory().size)
            assertEquals(200, api.handle(request("PUT", "/v1/memory", """{"key":"fixture-0","value":"updated"}""")).status)
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `without a model profile can update ordinary settings`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val store = com.obot.app.agent.LocalAgentStore(app, com.obot.app.agent.InMemorySecretStore())
        val runtime = StandaloneOpenApiRuntime(app, store)
        val api = OpenApiController(runtime)
        val response = api.handle(request("PATCH", "/v1/settings", """{"max_steps":88}"""))
        assertEquals(200, response.status)
        assertEquals(88, store.loadConfig().maxSteps)
        assertTrue(store.loadConfig().vlmProfiles.isEmpty())
    }

    @Test
    fun `LAN backup excludes credentials and preserves destination listener on import`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val sourceProfile = com.obot.app.agent.VlmProfile(
            id = "src-profile",
            displayName = "源模型",
            template = com.obot.app.agent.VlmTemplate.CUSTOM_OPENAI_COMPATIBLE,
            baseUrl = "https://api.source.example/v1",
            apiKey = "fixture-source-key",
            model = "gpt-source",
        )
        val destProfile = com.obot.app.agent.VlmProfile(
            id = "dest-profile",
            displayName = "目标模型",
            template = com.obot.app.agent.VlmTemplate.CUSTOM_OPENAI_COMPATIBLE,
            baseUrl = "https://api.dest.example/v1",
            apiKey = "fixture-dest-key",
            model = "gpt-dest",
        )
        val source = com.obot.app.agent.LocalAgentStore(app, com.obot.app.agent.InMemorySecretStore())
        source.saveConfig(
            com.obot.app.agent.AgentConfig(
                apiPort = 8877,
                vlmProfiles = listOf(sourceProfile),
                activeVlmProfileId = sourceProfile.id,
            ),
        )
        val destination = com.obot.app.agent.LocalAgentStore(app, com.obot.app.agent.InMemorySecretStore())
        destination.saveConfig(
            com.obot.app.agent.AgentConfig(
                apiEnabled = true,
                vlmProfiles = listOf(destProfile),
                activeVlmProfileId = destProfile.id,
            ),
        )
        val passphrase = "test-only-passphrase"
        val backup = requireNotNull(StandaloneOpenApiRuntime(app, source).exportBackup(passphrase))
        val decoded = com.obot.app.agent.AgentBackup.open(backup, passphrase.toCharArray())
        assertFalse("备份载荷不得泄漏源端 VLM API Key", decoded.contains("fixture-source-key"))
        assertEquals(ApiBackupImportResult.OK, StandaloneOpenApiRuntime(app, destination).importBackup(backup, passphrase))
        val afterImport = destination.loadConfig()
        assertEquals(8765, afterImport.apiPort)
        assertTrue(afterImport.apiEnabled)
        assertEquals(listOf(destProfile), afterImport.vlmProfiles)
        assertEquals(destProfile.id, afterImport.activeVlmProfileId)
    }

    @Test
    fun `production backup export and import round trips through the encrypted store`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val store = com.obot.app.agent.LocalAgentStore(
            app,
            com.obot.app.agent.InMemorySecretStore(),
        )
        store.putMemory("城市", "杭州")
        val runtime = StandaloneOpenApiRuntime(app, store)
        val passphrase = "correct-horse-battery"
        val backup = runtime.exportBackup(passphrase)
        assertNotNull(backup)

        store.putMemory("城市", "北京")
        assertEquals("北京", store.loadMemory()["城市"])

        assertEquals(ApiBackupImportResult.OK, runtime.importBackup(backup!!, passphrase))
        assertEquals("杭州", runtime.memoryJson().getString("城市"))

        // 错误口令必须零损坏：现值保持不变。
        assertEquals(ApiBackupImportResult.REJECTED, runtime.importBackup(backup, "wrong-passphrase-1"))
        assertEquals("杭州", store.loadMemory()["城市"])
    }

    // ---- real socket boundaries ----

    private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

    private fun startServer(runtime: SurfaceRuntime, importMaxBodyBytes: Int = OpenApiHttpServer.DEFAULT_MAX_IMPORT_BODY_BYTES): Pair<Int, OpenApiController> {
        auditRoot = File.createTempFile("obot-surface-audit", "").let { file ->
            file.delete()
            File(file.parentFile, file.name + "-dir")
        }
        val audit = ApiAuditLog(auditRoot)
        val controller = OpenApiController(runtime, auditLog = audit)
        val created = OpenApiHttpServer(
            controller = controller,
            auditLog = audit,
            rateLimiter = ApiRateLimiter(maxRequests = 10_000),
            importMaxBodyBytes = importMaxBodyBytes,
        )
        val port = freePort()
        assertTrue(created.start(port, "127.0.0.1"))
        server = created
        return port to controller
    }

    private fun raw(
        port: Int,
        method: String,
        path: String,
        body: String? = null,
        omitBody: Boolean = false,
    ): Triple<Int, ByteArray, String> {
        Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 2_000)
            socket.soTimeout = 3_000
            val payload = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
            val head = buildString {
                append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                append("Host: 127.0.0.1\r\n")
                if (body != null) {
                    append("Content-Type: application/json\r\n")
                    append("Content-Length: ").append(payload.size).append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            socket.getOutputStream().apply {
                write(head.toByteArray(Charsets.UTF_8))
                if (payload.isNotEmpty() && !omitBody) write(payload)
                flush()
            }
            val rawBytes = socket.getInputStream().readBytes()
            val split = rawBytes.indexOfSequence("\r\n\r\n".toByteArray())
            val header = rawBytes.copyOfRange(0, split).toString(Charsets.UTF_8)
            val status = header.substringBefore("\r\n").split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            val contentType = header.lineSequence().firstOrNull { it.startsWith("Content-Type:", ignoreCase = true) }
                ?.substringAfter(':')?.trim().orEmpty()
            return Triple(status, rawBytes.copyOfRange(split + 4, rawBytes.size), contentType)
        }
    }

    private fun ByteArray.indexOfSequence(needle: ByteArray): Int {
        if (needle.isEmpty()) return 0
        outer@ for (i in 0..size - needle.size) {
            for (j in needle.indices) {
                if (this[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    @Test
    fun `screenshot over a real socket returns raw jpeg bytes and errors stay json`() {
        val runtime = SurfaceRuntime()
        val (port, _) = startServer(runtime)

        val (status, bytes, contentType) = raw(port, "GET", "/v1/screenshot?max_short_side=500&quality=41")
        assertEquals(200, status)
        assertEquals("image/jpeg", contentType)
        assertTrue(bytes.isNotEmpty())
        assertEquals(500, runtime.lastShotShortSide)
        assertEquals(41, runtime.lastShotQuality)

        runtime.screenshot = ApiScreenshot.Locked
        val (errorStatus, errorBytes, errorType) = raw(port, "GET", "/v1/screenshot")
        assertEquals(403, errorStatus)
        assertTrue(errorType.startsWith("application/json"))
        assertEquals("SCREENSHOT_LOCKED", JSONObject(errorBytes.toString(Charsets.UTF_8)).getString("error_code"))
    }

    @Test
    fun `backup import accepts a body above the default cap but still rejects oversize`() {
        val runtime = SurfaceRuntime()
        val (port, _) = startServer(runtime, importMaxBodyBytes = 128 * 1024)

        val bigBackup = "x".repeat(OpenApiHttpServer.DEFAULT_MAX_BODY_BYTES + 1024)
        val body = JSONObject().put("backup", bigBackup).put("passphrase", "correct-horse-battery").toString()
        val (status, _, _) = raw(port, "POST", "/v1/backup/import", body)
        assertEquals(200, status)
        assertEquals(1, runtime.imported.size)

        val tooBig = JSONObject()
            .put("backup", "x".repeat(128 * 1024))
            .put("passphrase", "correct-horse-battery")
            .toString()
        // 超限时服务端读完头部即返回 413 并关闭连接；只发头部避免客户端因未读正文收 RST。
        val (rejected, _, _) = raw(port, "POST", "/v1/backup/import", tooBig, omitBody = true)
        assertEquals(413, rejected)
        assertEquals(1, runtime.imported.size)
    }

    @Test
    fun `production listener moves after PATCH and keeps serving after an occupied port is rejected`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val store = com.obot.app.agent.LocalAgentStore(app, com.obot.app.agent.InMemorySecretStore())
        val port = freePort()
        val nextPort = freePort()
        store.saveConfig(AgentConfig(apiEnabled = true, apiPort = port))
        OpenApiServiceHost.resetForTest()
        OpenApiServiceHost.accessibilityBoundProbe = { true }
        try {
            assertTrue(OpenApiServiceHost.sync(app, store))
            ServerSocket(0).use { occupied ->
                val rejection = raw(port, "PATCH", "/v1/settings", """{"api_port":${occupied.localPort}}""")
                assertEquals(409, rejection.first)
                assertEquals(port, store.loadConfig().apiPort)
                assertEquals(200, raw(port, "GET", "/v1/health").first)
            }
            assertEquals(200, raw(port, "PATCH", "/v1/settings", """{"api_port":$nextPort}""").first)
            awaitListenerPort(nextPort)
            assertEquals(200, raw(nextPort, "GET", "/v1/health").first)
            assertTrue(runCatching { raw(port, "GET", "/v1/health") }.isFailure)

            val (status, bytes, _) = raw(nextPort, "PATCH", "/v1/settings", """{"api_enabled":false}""")
            assertEquals(200, status)
            assertFalse(JSONObject(bytes.toString(Charsets.UTF_8)).getJSONObject("settings").getBoolean("api_enabled"))
            awaitListenerPort(0)
            assertTrue(runCatching { raw(nextPort, "GET", "/v1/health") }.isFailure)
        } finally {
            OpenApiServiceHost.resetForTest()
        }
    }

    private fun awaitListenerPort(expected: Int) {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
        while (OpenApiServiceHost.boundPort() != expected && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(expected, OpenApiServiceHost.boundPort())
    }
    @Test
    fun `voice listen returns unified missing permission when phone mic blocked`() {
        val runtime = SurfaceRuntime()
        runtime.phoneMicBlock = PermissionRegistry.spec("microphone_record")!!
        val api = controller(runtime)

        val blocked = api.handle(request("POST", "/v1/voice/listen", """{"timeout_ms":2500}"""))
        assertEquals(403, blocked.status)
        val blockedJson = json(blocked)
        assertEquals("PERMISSION_REQUIRED", blockedJson.getString("error_code"))
        assertEquals("microphone_record", blockedJson.getString("permission"))
        assertEquals("voice_listen_phone_mic", blockedJson.getString("capability"))
        assertFalse(blockedJson.getBoolean("granted"))
        assertEquals("runtime_dialog", blockedJson.getString("auth_type"))
        assertEquals(android.Manifest.permission.RECORD_AUDIO, blockedJson.getString("auth_target"))
        assertTrue(blockedJson.getString("hint").isNotBlank())
        assertEquals(0L, runtime.lastListenTimeout)

        runtime.phoneMicBlock = null
        assertEquals(200, api.handle(request("POST", "/v1/voice/listen")).status)
    }

    @Test
    fun `files endpoints return 404 on missing dir and map DELETE outcomes cleanly`() {
        val runtime = SurfaceRuntime()
        val api = controller(runtime)

        runtime.managedListNotFound = true
        val missingList = api.handle(request("GET", "/v1/files/list", query = mapOf("path" to "public/Missing")))
        assertEquals(404, missingList.status)
        runtime.managedListNotFound = false

        val uploadPublic = api.handle(
            ApiHttpRequest(
                method = "POST",
                path = "/v1/files",
                query = emptyMap(),
                headers = mapOf("content-type" to "text/plain", "x-file-name" to "note.txt"),
                body = ByteArray(0),
                remoteAddress = "127.0.0.1",
                bodyStream = java.io.ByteArrayInputStream("hi".toByteArray()),
                declaredBodyBytes = 2L,
            ),
        )
        assertEquals(200, uploadPublic.status)
        val relPath = json(uploadPublic).getString("path")
        assertEquals("public/Download/note.txt", relPath)

        val deleted = api.handle(request("DELETE", "/v1/files", query = mapOf("path" to relPath)))
        assertEquals(200, deleted.status)
        assertTrue(json(deleted).getBoolean("deleted"))
        assertEquals(relPath, json(deleted).getString("path"))
        assertEquals(listOf(relPath), runtime.deletedManagedPaths)

        runtime.managedDeleteResult = ApiFileDeleteResult.Missing("files_all")
        val deniedMissingPerm = api.handle(request("DELETE", "/v1/files", query = mapOf("path" to "public/Download/a.txt")))
        assertEquals(403, deniedMissingPerm.status)
        assertEquals("PERMISSION_REQUIRED", json(deniedMissingPerm).getString("error_code"))
        assertEquals("files_all", json(deniedMissingPerm).getString("permission"))

        runtime.managedDeleteResult = ApiFileDeleteResult.Forbidden("仅允许删除应用自身写入的公共文件")
        val forbidden = api.handle(request("DELETE", "/v1/files", query = mapOf("path" to "public/DCIM/Camera/user.jpg")))
        assertEquals(403, forbidden.status)
        assertEquals("DELETE_NOT_ALLOWED", json(forbidden).getString("error_code"))

        runtime.managedDeleteResult = ApiFileDeleteResult.NotFound
        val notFound = api.handle(request("DELETE", "/v1/files", query = mapOf("path" to "app/missing.txt")))
        assertEquals(404, notFound.status)

        runtime.managedDeleteResult = ApiFileDeleteResult.InvalidPath("不允许删除目录")
        val invalid = api.handle(request("DELETE", "/v1/files", query = mapOf("path" to "public/DCIM")))
        assertEquals(400, invalid.status)
        assertEquals("INVALID_PATH", json(invalid).getString("error_code"))

        runtime.managedDeleteResult = ApiFileDeleteResult.Failed("文件删除失败：权限拒绝")
        val failedDelete = api.handle(request("DELETE", "/v1/files", query = mapOf("path" to "app/locked.txt")))
        assertEquals(500, failedDelete.status)
        assertEquals("FILE_DELETE_FAILED", json(failedDelete).getString("error_code"))

        runtime.managedDeleteResult = null
        runtime.fileStub = ApiFileUploadResult(ok = false, errorCode = "FILE_WRITE_FAILED", error = "磁盘不可写")
        val failedUpload = api.handle(
            ApiHttpRequest(
                method = "POST",
                path = "/v1/files",
                query = emptyMap(),
                headers = mapOf("content-type" to "text/plain", "x-file-name" to "fail.txt"),
                body = ByteArray(0),
                remoteAddress = "127.0.0.1",
                bodyStream = java.io.ByteArrayInputStream("hi".toByteArray()),
                declaredBodyBytes = 2L,
            ),
        )
        assertEquals(500, failedUpload.status)
        assertEquals("FILE_WRITE_FAILED", json(failedUpload).getString("error_code"))
    }

    @Test
    fun `production runtime maps NUL paths to 400 INVALID_PATH on list read and delete`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val store = com.obot.app.agent.LocalAgentStore(app, com.obot.app.agent.InMemorySecretStore())
        val api = OpenApiController(StandaloneOpenApiRuntime(app, store))
        val nulPath = "app/bad\u0000name"
        listOf(
            "GET" to "/v1/files/list",
            "GET" to "/v1/files/read",
            "DELETE" to "/v1/files",
        ).forEach { (method, route) ->
            val response = api.handle(request(method, route, query = mapOf("path" to nulPath)))
            assertEquals("$method $route", 400, response.status)
            assertEquals("$method $route", "INVALID_PATH", json(response).getString("error_code"))
        }
    }

    @Test
    fun `minimal mode microphone permission request maps to 501 unsupported`() {
        val runtime = SurfaceRuntime()
        runtime.minimalMode = true
        runtime.permissionRequestOutcome = ApiPermissionRequestOutcome.UnsupportedInMinimalMode
        val api = controller(runtime)
        val response = api.handle(
            request("POST", "/v1/permissions/request", """{"permission":"microphone_record"}"""),
        )
        assertEquals(501, response.status)
        assertEquals("UNSUPPORTED_IN_MINIMAL_MODE", json(response).getString("error_code"))
        assertEquals("microphone_record", runtime.lastPermissionRequestId)
    }
}
