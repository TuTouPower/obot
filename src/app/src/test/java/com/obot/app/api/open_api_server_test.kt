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
import com.obot.app.agent.testAgentConfig
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class OpenApiServerTest {
    private class FakeRuntime : OpenApiRuntime {
        var busy = false
        var minimalMode = false
        override fun minimalModeEnabled(): Boolean = minimalMode
        var onFinished: ((ApiTaskResult) -> Unit)? = null
        var onFollowUp: ((ApiTaskResult) -> Unit)? = null
        var nextStartAccepted = true
        var followUpAccepted = true
        var expiredFlag = false
        var atomicCalls = 0
        var stops = 0
        var saved: AgentConfig? = null
        var historyCleared = false
        var observationCalls = 0
        var lastObservationIncludeScreenshot = false
        var unpairCalls = 0
        var disconnectCalls = 0
        var firmwareUpgradeCalls = 0
        var speakCalls = 0
        var executeStarted: CountDownLatch? = null
        var executeGate: CountDownLatch? = null
        var uploadStarted: CountDownLatch? = null
        var nextExecuteResult: ExecutionResult? = null
        val localTasks = mutableListOf<JSONObject>()
        val actions = mutableListOf<AgentAction>()
        val logReader = FakeLogReader()

        override fun isExecutionBusy(): Boolean = busy

        override fun startTask(goal: String, onFinished: (ApiTaskResult) -> Unit): Boolean {
            if (!nextStartAccepted) return false
            this.onFinished = onFinished
            busy = true
            return true
        }

        override fun submitFollowUp(answer: String, onFinished: (ApiTaskResult) -> Unit): Boolean {
            if (!followUpAccepted) return false
            this.onFollowUp = onFinished
            busy = true
            return true
        }

        override fun wasIrreversibleConfirmationExpired(): Boolean = expiredFlag

        override fun stopAll(): Long {
            stops++
            busy = false
            return 12L
        }

        override fun observation(includeScreenshot: Boolean): JSONObject {
            observationCalls++
            lastObservationIncludeScreenshot = includeScreenshot
            return JSONObject()
                .put("ok", true)
                .put("foreground_package", "com.obot.testapp")
                .put("locked", false)
                .put("secure_frame", false)
                .put("password_field", false)
                .put("elements", "@1 可点:提交(500,900)")
                .put("element_count", 1)
                .put("screenshot_base64", if (includeScreenshot) "ZmFrZQ==" else JSONObject.NULL)
                .put("width", 1080)
                .put("height", 2400)
        }

        override fun execute(action: AgentAction): ExecutionResult {
            atomicCalls++
            actions += action
            executeStarted?.countDown()
            executeGate?.await(5, TimeUnit.SECONDS)
            return nextExecuteResult ?: ExecutionResult(true, "已执行")
        }

        override fun uploadFile(
            input: java.io.InputStream,
            declaredBytes: Long,
            contentType: String?,
            fileName: String?,
        ): ApiFileUploadResult {
            // 阻塞读尽声明体：供停服断连用例占用在途连接（客户端中途断开则抛错冒泡给上层清理）。
            uploadStarted?.countDown()
            val bytes = input.readBytes()
            return ApiFileUploadResult(
                ok = true, displayName = fileName.orEmpty(),
                mimeType = contentType ?: "application/octet-stream",
                sizeBytes = bytes.size.toLong(), contentUri = "content://media/external/downloads/1",
            )
        }

        override fun peripheralJson(): JSONObject = JSONObject()
            .put("connected", true)
            .put("mode", "usb_abs")
            .put("transport", "usb_cdc")
            .put("link_summary", "有线控制 · usb_abs")
        override fun connectPeripheral(): Boolean = true
        override fun disconnectPeripheral(): Boolean = run { disconnectCalls++; true }
        override fun unpairPeripheral(): Boolean = run { unpairCalls++; true }
        override fun upgradePeripheralFirmware(): Boolean = run { firmwareUpgradeCalls++; true }

        override fun wakeWordsJson(): JSONObject = JSONObject()
            .put("active_wake_word", "hi")
            .put("wake_words", JSONArray(listOf("hi")))

        override fun selectWakeWord(wordId: String): Boolean = true
        override fun speak(text: String): Boolean = run { speakCalls++; true }
        override fun triggerListen(): Boolean = true

        override fun historyJson(): JSONArray = JSONArray().apply {
            localTasks.forEach { put(it) }
        }

        override fun clearHistory() { historyCleared = true }

        var deviceName = "Pixel-1234"
        var beforeDeviceCommit: (() -> Unit)? = null

        override fun currentConfig(): AgentConfig =
            saved ?: testAgentConfig().copy(apiEnabled = true)

        override fun saveConfig(config: AgentConfig): Boolean {
            saved = config
            return true
        }

        override fun updateConfig(transform: (AgentConfig) -> AgentConfig?): AgentConfig? {
            val current = saved ?: testAgentConfig().copy(apiEnabled = true)
            val updated = transform(current) ?: return null
            saved = updated
            return updated
        }

        override fun deviceJson(): JSONObject = JSONObject()
            .put(OpenApiController.DEVICE_ID, "dev-fixture")
            .put(OpenApiController.DEVICE_NAME, deviceName)
            .put(OpenApiController.DEVICE_EDITION, "standalone")

        override fun saveDeviceIdentity(transform: (AgentConfig) -> AgentConfig?): AgentConfig? {
            // 模拟「另一请求在本请求提交窗口内先写入」：hook 在读取锁内最新快照之前执行。
            beforeDeviceCommit?.let { hook ->
                beforeDeviceCommit = null
                hook()
            }
            val current = saved ?: testAgentConfig().copy(apiEnabled = true)
            val updated = transform(current) ?: return null
            saved = updated
            deviceName = updated.deviceName
            return updated
        }

        override fun probeVlm(profile: VlmProfile): VlmProbeOutcome =
            VlmProbeOutcome(VlmProbeStatus.PASSED, "通过")

        override fun runtimeLogReader(): RuntimeLogReader = logReader

        var screenshotResult: ApiScreenshot = ApiScreenshot.Jpeg(byteArrayOf(1, 2, 3), 1080, 2400)
        var lastScreenshotMaxShortSide = 0
        var lastScreenshotQuality = 0
        var elementResolution: ApiElementResolution =
            ApiElementResolution.Resolved(AgentAction.Tap(500, 800), "@1", "提交", "exact")
        var openUrlResult = ApiOpenUrlResult(ok = true, foregroundPackage = "com.obot.testapp")
        var clipboardText: String? = "初始剪贴板"
        var clipboardReadResult: ApiClipboardReadResult? = null
        var clipboardNeedsFocus = false
        var clipboardWrites = mutableListOf<String>()
        val memory = mutableMapOf<String, String>()
        var backupExport: String? = "{\"format\":\"obot-agent-backup-v1\"}"
        var backupImportResult = ApiBackupImportResult.OK
        var importedBackups = mutableListOf<String>()
        var clearLogsCalls = 0
        var voiceTranscriptResult = ApiVoiceTranscript(text = "打开设置", final = true, atMs = 1000L)
        var listenResult: ApiVoiceListenResult = ApiVoiceListenResult.Completed(
            ApiVoiceTranscript(text = "开始任务", final = true, atMs = 2000L),
        )
        var listenCalls = 0
        var lastListenTimeoutMs = 0L
        var pointer = "auto"
        var theme = "system"
        var voiceModeApplied = 0
        var listenerSyncs = 0

        override fun listMedia(limit: Int): ApiMediaListResult = ApiMediaListResult.Ready(
            org.json.JSONObject()
                .put("ok", true)
                .put("scope", "unavailable")
                .put("items", org.json.JSONArray())
        )

        override fun downloadMedia(mediaId: Long): ApiMediaDownloadResult = ApiMediaDownloadResult.NotFound

        override fun permissionStatusJson(): org.json.JSONObject = org.json.JSONObject()
            .put("ok", true)
            .put("permissions", org.json.JSONArray())

        override fun requestOptionalPermission(permissionId: String): ApiPermissionRequestOutcome =
            ApiPermissionRequestOutcome.UnknownPermission

        override fun listManagedFiles(path: String, limit: Int): ApiFilesListResult =
            ApiFilesListResult.Ready(
                org.json.JSONObject().put("ok", true).put("entries", org.json.JSONArray())
            )

        override fun readManagedFile(path: String): ApiFileReadResult = ApiFileReadResult.NotFound

        override fun deleteManagedFile(path: String): ApiFileDeleteResult = ApiFileDeleteResult.NotFound

        override fun writeAppFile(
            input: java.io.InputStream,
            declaredBytes: Long,
            contentType: String?,
            fileName: String?,
        ): ApiFileUploadResult =
            ApiFileUploadResult(ok = false, errorCode = "UNSUPPORTED", error = "未实现")

        override fun isAllFilesAccessGranted(): Boolean = true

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
            return screenshotResult
        }

        override fun installedApps(query: String): List<Pair<String, String>> {
            val all = listOf(
                "com.obot.testapp" to "测试应用",
                "com.android.settings" to "设置",
                "com.tencent.mm" to "微信",
            )
            return all.filter { query.isEmpty() || it.first.contains(query) || it.second.contains(query) }
        }

        override fun readinessJson(): JSONObject = JSONObject()
            .put("ok", true)
            .put("edition", "standalone")
            .put("vlm_applicable", true)
            .put("all_ready", true)

        var auditReader: ApiAuditLog? = null
        override fun auditEntries(limit: Int): JSONArray = auditReader?.recent(limit) ?: JSONArray().apply {
            repeat(limit.coerceAtMost(2)) { put(JSONObject().put("path", "/v1/health")) }
        }

        override fun resolveElement(target: String, signature: String?): ApiElementResolution {
            lastTapElementSignature = signature
            return elementResolution
        }

        var lastTapElementSignature: String? = null

        override fun openUrl(uri: String): ApiOpenUrlResult = openUrlResult

        override fun clipboardRead(): ApiClipboardReadResult =
            clipboardReadResult ?: ApiClipboardReadResult.Read(clipboardText)
        override fun clipboardReadRequiresFocus(): Boolean = clipboardNeedsFocus

        override fun clipboardWrite(text: String): Boolean {
            clipboardWrites += text
            clipboardText = text
            return true
        }

        override fun memoryJson(): JSONObject = JSONObject().apply {
            memory.forEach { (key, value) -> put(key, value) }
        }

        override fun putMemory(key: String, value: String): Boolean {
            memory[key] = value
            return true
        }

        override fun deleteMemory(key: String): Boolean = memory.remove(key) != null

        override fun exportBackup(passphrase: String): String? = backupExport

        override fun importBackup(backup: String, passphrase: String): ApiBackupImportResult {
            importedBackups += backup
            return backupImportResult
        }

        override fun clearRuntimeLogs(): Boolean {
            clearLogsCalls++
            return true
        }

        override fun voiceTranscript(): ApiVoiceTranscript = voiceTranscriptResult

        override fun listenForTranscript(timeoutMs: Long): ApiVoiceListenResult {
            listenCalls++
            lastListenTimeoutMs = timeoutMs
            return listenResult
        }

        override fun pointerPolicy(): String =
            (saved ?: testAgentConfig().copy(apiEnabled = true)).pointerPolicy.storageValue

        override fun themeMode(): String =
            (saved ?: testAgentConfig().copy(apiEnabled = true)).themeMode.storageValue

        override fun applyVoiceSourceMode() {
            voiceModeApplied++
        }

        override fun syncApiListener(expected: AgentConfig, reservedSocket: ServerSocket?) {
            reservedSocket?.close()
            listenerSyncs++
        }

        fun finish(status: String = "finished", reply: String = "完成") {
            busy = false
            onFinished?.invoke(ApiTaskResult(status, 2, reply, runtimeLogId = "log-1"))
        }
    }

    private class FakeLogReader : RuntimeLogReader {
        var readTaskCalls = 0
        var readTaskMetaCalls = 0
        var readScreenshotCalls = 0

        private val summary = RuntimeLogTaskSummary("log-1", "目标", "finished", "m", 1, 2, 1, 10)

        override fun listTasks(): List<RuntimeLogTaskSummary> = listOf(summary)

        override fun readTask(taskId: String): RuntimeLogTask? {
            readTaskCalls++
            return if (taskId == "log-1") {
                RuntimeLogTask(summary, "{\"kind\":\"step\"}\n", mapOf(1 to byteArrayOf(1, 2, 3)))
            } else {
                null
            }
        }

        override fun readTaskMeta(taskId: String): RuntimeLogTaskMeta? {
            readTaskMetaCalls++
            return if (taskId == "log-1") {
                RuntimeLogTaskMeta(summary, "{\"kind\":\"step\"}\n", listOf(1))
            } else {
                null
            }
        }

        override fun readScreenshot(taskId: String, step: Int): ByteArray? {
            readScreenshotCalls++
            return if (taskId == "log-1" && step == 1) byteArrayOf(1, 2, 3) else null
        }

        override fun usage(): RuntimeLogUsage = RuntimeLogUsage(10, 100)
    }

    private var server: OpenApiHttpServer? = null
    private var manager: OpenApiServerManager? = null
    private var auditRoot: File? = null

    @After
    fun tearDown() {
        server?.stop()
        manager?.stop()
        auditRoot?.deleteRecursively()
    }

    private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

    private fun startServer(
        runtime: FakeRuntime = FakeRuntime(),
        maxBodyBytes: Int = OpenApiHttpServer.DEFAULT_MAX_BODY_BYTES,
        maxWorkers: Int = OpenApiHttpServer.DEFAULT_MAX_WORKERS,
        maxQueuedConnections: Int = OpenApiHttpServer.DEFAULT_MAX_QUEUED_CONNECTIONS,
        maxRequestsPerWindow: Int = 1_000,
    ): Pair<Int, OpenApiHttpServer> {
        auditRoot = File.createTempFile("obot-api-audit", "").let { file ->
            file.delete()
            File(file.parentFile, file.name + "-dir")
        }
        val audit = ApiAuditLog(auditRoot)
        runtime.auditReader = audit
        val controller = OpenApiController(runtime, auditLog = audit)
        val created = OpenApiHttpServer(
            controller = controller,
            auditLog = audit,
            rateLimiter = ApiRateLimiter(maxRequests = maxRequestsPerWindow),
            maxBodyBytes = maxBodyBytes,
            maxWorkers = maxWorkers,
            maxQueuedConnections = maxQueuedConnections,
        )
        val port = freePort()
        assertTrue(created.start(port, "127.0.0.1"))
        server = created
        return port to created
    }

    private fun request(
        port: Int,
        method: String,
        path: String,
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): Triple<Int, String, String> {
        val connection = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 2_000
        connection.readTimeout = 3_000
        headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            val bytes = body.toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
        }
        val status = connection.responseCode
        val stream = if (status >= 400) connection.errorStream else connection.inputStream
        val text = stream?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
        val contentType = connection.getHeaderField("Content-Type").orEmpty()
        connection.disconnect()
        return Triple(status, text, contentType)
    }

    /** HttpURLConnection 不允许 PATCH：用裸 socket 发送任意方法。 */
    private fun rawRequest(
        port: Int,
        method: String,
        path: String,
        body: String? = null,
    ): Triple<Int, String, String> {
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
                if (payload.isNotEmpty()) write(payload)
                flush()
            }
            val raw = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            val status = raw.substringBefore("\r\n").split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            val bodyText = raw.substringAfter("\r\n\r\n", "")
            return Triple(status, bodyText, "")
        }
    }

    @Test
    fun `zero auth request matrix serves headerless and arbitrary authorization headers`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        val authVariants = listOf(
            emptyMap(),
            mapOf("Authorization" to "Bearer anything"),
            mapOf("Authorization" to "garbage"),
            mapOf("Authorization" to ""),
        )
        authVariants.forEach { headers ->
            val health = request(port, "GET", "/v1/health", headers = headers)
            assertEquals("health 应零鉴权放行", 200, health.first)
            assertTrue(health.second.contains("obot-open-api"))
            assertEquals(
                "observation 应零鉴权放行",
                200,
                request(port, "GET", "/v1/observation", headers = headers).first,
            )
            assertEquals(
                "settings 应零鉴权放行",
                200,
                request(port, "GET", "/v1/settings", headers = headers).first,
            )
            runtime.busy = false
            assertEquals(
                "原子动作应零鉴权放行",
                200,
                request(port, "POST", "/v1/actions/tap", """{"x":10,"y":20}""", headers = headers).first,
            )
        }
        assertTrue(runtime.atomicCalls >= authVariants.size)
        assertFalse(
            "零鉴权后不得再返回 401",
            request(port, "GET", "/v1/health", headers = mapOf("Authorization" to "Bearer nope")).first == 401,
        )
    }

    @Test
    fun `emergency stop bypasses exhausted inbound rate limit`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime, maxRequestsPerWindow = 1)
        assertEquals(200, request(port, "GET", "/v1/health").first)
        assertEquals(429, request(port, "GET", "/v1/health").first)

        val stop = request(port, "POST", "/v1/tasks/stop")
        assertEquals(200, stop.first)
        assertTrue(JSONObject(stop.second).getBoolean("stopped"))
        assertEquals(1, runtime.stops)

        assertEquals(429, request(port, "GET", "/v1/health").first)
        val taskStop = request(port, "POST", "/v1/tasks/api-1/stop")
        assertEquals(404, taskStop.first)
        assertEquals(429, request(port, "GET", "/v1/health").first)
        // 非 POST 与非法任务 id 不享受豁免，仍受限流约束。
        assertEquals(429, request(port, "GET", "/v1/tasks/api-1/stop").first)
        assertEquals(429, request(port, "POST", "/v1/tasks/-bad/stop").first)
    }

    @Test
    fun `health reports device identity edition busy and peripheral link`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        val body = JSONObject(request(port, "GET", "/v1/health").second)
        assertEquals("dev-fixture", body.getString("device_id"))
        assertEquals("Pixel-1234", body.getString("device_name"))
        assertFalse("device_group 已随 t0181 移除", body.has("device_group"))
        assertEquals("standalone", body.getString("edition"))
        assertEquals("usb_cdc", body.getString("peripheral_link"))
        assertTrue(body.getBoolean("peripheral_connected"))
        assertFalse(body.getBoolean("busy"))
    }

    @Test
    fun `device patch updates name only and rejects group field and invalid input`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        val patched = rawRequest(port, "PATCH", "/v1/device", """{"device_name":"#01号机"}""")
        assertEquals(200, patched.first)
        val device = JSONObject(patched.second).getJSONObject("device")
        assertEquals("#01号机", device.getString("device_name"))
        assertFalse("device_group 已移除不得回显", device.has("device_group"))
        assertEquals("#01号机", runtime.deviceName)
        assertEquals("#01号机", runtime.saved!!.deviceName)

        // 带 device_group 的请求整体拒绝且不改名（零兼容，t0181）。
        val withGroup = rawRequest(
            port, "PATCH", "/v1/device", """{"device_name":"不应落盘","device_group":"A"}""",
        )
        assertEquals(400, withGroup.first)
        assertEquals("#01号机", runtime.deviceName)
        assertEquals("#01号机", runtime.saved!!.deviceName)

        val reread = JSONObject(request(port, "GET", "/v1/device").second).getJSONObject("device")
        assertEquals("#01号机", reread.getString("device_name"))
        assertFalse(reread.has("device_group"))

        assertEquals(400, rawRequest(port, "PATCH", "/v1/device", """{"device_name":"   "}""").first)
        assertEquals(
            400,
            rawRequest(port, "PATCH", "/v1/device", """{"device_name":"${"x".repeat(33)}"}""").first,
        )
        assertEquals(400, rawRequest(port, "PATCH", "/v1/device", "{}").first)
        // 非字符串 JSON 值必须 400 且不落盘：optString 会把 null/数字/对象/数组/布尔转成
        // "null"/"1"/"{...}" 文本，曾作为设备名落盘并广播成 mDNS 实例名与 TXT。
        listOf(
            """{"device_name":null}""",
            """{"device_name":1}""",
            """{"device_name":{"a":1}}""",
            """{"device_name":["a"]}""",
            """{"device_name":true}""",
            """{"device_group":"A"}""",
        ).forEach { payload ->
            val status = rawRequest(port, "PATCH", "/v1/device", payload).first
            assertEquals("负载 $payload 必须 400", 400, status)
        }
        assertEquals("非字符串值的请求不得改写设备名", "#01号机", runtime.deviceName)
        assertEquals("#01号机", runtime.saved!!.deviceName)
        assertEquals(
            "#01号机",
            JSONObject(request(port, "GET", "/v1/device").second).getJSONObject("device").getString("device_name"),
        )
        assertEquals("#01号机", runtime.deviceName)
        // 只有 PATCH 是登记方法：POST /v1/device 必须 405，与 SKILL/路由表一致。
        assertEquals(405, rawRequest(port, "POST", "/v1/device", "{}").first)
    }

    @Test
    fun `device patch writes only supplied name and cannot roll back a concurrent port write`() {
        val runtime = FakeRuntime()
        runtime.saved = testAgentConfig().copy(apiEnabled = true, deviceName = "N0", apiPort = 18765)
        runtime.deviceName = "N0"
        // 模拟并发端点在提交窗口内先写入 apiPort：T1 只改名不得把端口回滚成旧值。
        runtime.beforeDeviceCommit = {
            runtime.saved = runtime.saved!!.copy(apiPort = 18766)
        }
        val (port, _) = startServer(runtime)
        val patched = rawRequest(port, "PATCH", "/v1/device", """{"device_name":"#01号机"}""")
        assertEquals(200, patched.first)
        assertEquals("#01号机", runtime.saved!!.deviceName)
        assertEquals("并发写入的端口不得被单字段改名回滚", 18766, runtime.saved!!.apiPort)

        val reread = JSONObject(request(port, "GET", "/v1/device").second).getJSONObject("device")
        assertEquals("#01号机", reread.getString("device_name"))
        assertFalse(reread.has("device_group"))
    }

    @Test
    fun `risk guard setting reads back and audits old to new values`() {
        val runtime = FakeRuntime()
        runtime.saved = testAgentConfig().copy(apiEnabled = true, riskGuardEnabled = true)
        val (port, _) = startServer(runtime)
        val off = rawRequest(port, "PATCH", "/v1/settings", """{"risk_guard_enabled":false}""")
        assertEquals(200, off.first)
        assertFalse(JSONObject(off.second).getJSONObject("settings").getBoolean("risk_guard_enabled"))
        assertFalse(runtime.saved!!.riskGuardEnabled)
        assertEquals(
            false,
            JSONObject(request(port, "GET", "/v1/settings").second)
                .getJSONObject("settings")
                .getBoolean("risk_guard_enabled"),
        )

        val on = rawRequest(port, "PATCH", "/v1/settings", """{"risk_guard_enabled":true}""")
        assertEquals(200, on.first)
        assertTrue(runtime.saved!!.riskGuardEnabled)
        assertEquals(
            "改回 true 后必须经 GET 回读为 true",
            true,
            JSONObject(request(port, "GET", "/v1/settings").second)
                .getJSONObject("settings")
                .getBoolean("risk_guard_enabled"),
        )

        val invalid = rawRequest(port, "PATCH", "/v1/settings", """{"risk_guard_enabled":"no"}""")
        assertEquals(400, invalid.first)
        assertTrue(runtime.saved!!.riskGuardEnabled)

        val auditFile = File(auditRoot, ApiAuditLog.FILE_NAME)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline &&
            (!auditFile.isFile || !auditFile.readText(Charsets.UTF_8).contains("\"old\""))
        ) {
            Thread.sleep(10)
        }
        val audit = auditFile.readText(Charsets.UTF_8)
        assertTrue(audit.contains("\"change\":\"risk_guard_enabled\""))
        assertTrue(audit.contains("\"old\":\"true\""))
        assertTrue(audit.contains("\"new\":\"false\""))
        assertTrue(audit.contains("\"old\":\"false\""))
        assertTrue(audit.contains("\"new\":\"true\""))
        assertTrue(audit.contains("api:127.0.0.1"))
    }

    @Test
    fun `every documented settings parameter is writable and reads back`() {
        val runtime = FakeRuntime()
        runtime.saved = testAgentConfig().copy(apiEnabled = true)
        val (port, _) = startServer(runtime)
        // 文档参数集合取自路由表本身：新增或改名参数必须同时登记才能进入本断言，
        // 避免出现「文档写了、实现读的是另一个键」的静默失配（f0018）。
        val documented = OpenApiController.ROUTE_SPECS
            .first { it.template == "/v1/settings" }
            .params
        val targets: Map<String, Any> = linkedMapOf(
            "scope_mode" to "DEV_TEST",
            "announce_steps" to true,
            "execution_limit_mode" to "TIME",
            "max_steps" to 128,
            "max_duration_sec" to 600,
            "stuck_threshold" to 5,
            "capture_short_side" to 900,
            "max_history" to 20,
            "history_max_age_days" to 7,
            "runtime_log_quota_mb" to 250,
            "risk_guard_enabled" to false,
            "pointer_policy" to "ble_abs",
            "theme_mode" to "dark",
            "api_port" to 9876,
            "api_enabled" to false,
            "voice_source_mode" to "PHONE",
        )
        assertEquals("路由表参数与断言表必须一一对应", documented.sorted(), targets.keys.sorted())

        val initial = JSONObject(request(port, "GET", "/v1/settings").second).getJSONObject("settings")
        targets.forEach { (key, value) ->
            assertNotEquals("初始值不能等于目标值，否则断言恒真：$key", value, initial.get(key))
        }

        targets.forEach { (key, value) ->
            val patched = rawRequest(port, "PATCH", "/v1/settings", JSONObject().put(key, value).toString())
            assertEquals("$key 应返回 200：${patched.second}", 200, patched.first)
            assertEquals(
                "$key PATCH 响应回读",
                value,
                JSONObject(patched.second).getJSONObject("settings").get(key),
            )
            assertEquals(
                "$key GET 回读",
                value,
                JSONObject(request(port, "GET", "/v1/settings").second).getJSONObject("settings").get(key),
            )
        }

        // f0018 回归探针：未登记的旧别名不得再生效（文档键失配时正是它改了值）。
        val alias = rawRequest(port, "PATCH", "/v1/settings", """{"max_history_age_days":3}""")
        assertEquals(200, alias.first)
        assertEquals(
            "未登记的 max_history_age_days 不得改变历史留存天数",
            7,
            JSONObject(request(port, "GET", "/v1/settings").second)
                .getJSONObject("settings")
                .getInt("history_max_age_days"),
        )

        // 16 个可写字段每个变化都必须产出独立前后值审计记录，且 method 为真实 HTTP 方法。
        val auditFile = File(auditRoot, ApiAuditLog.FILE_NAME)
        val auditRows = if (auditFile.isFile) {
            auditFile.readLines().filter { it.isNotBlank() }.map { JSONObject(it) }
        } else {
            emptyList()
        }
        val changes = auditRows.filter { it.optJSONObject("extra")?.optString("change")?.isNotEmpty() == true }
        assertEquals("16 个字段应恰有 16 条设置变更审计：$changes", 16, changes.size)
        targets.forEach { (key, value) ->
            val rows = changes.filter { it.getJSONObject("extra").getString("change") == key }
            assertEquals("$key 应恰有一条变更审计", 1, rows.size)
            val row = rows.single()
            assertEquals("PATCH", row.getString("method"))
            assertEquals(200, row.getInt("status"))
            val extra = row.getJSONObject("extra")
            assertEquals(key, extra.getString("change"))
            assertEquals(initial.get(key).toString(), extra.getString("old"))
            assertEquals(value.toString(), extra.getString("new"))
            assertEquals("api:127.0.0.1", extra.getString("source"))
            assertFalse("审计条目不得含请求体明文", row.has("body"))
        }
    }

    @Test
    fun `POST settings audits actual method multi field and skips unchanged values`() {
        val runtime = FakeRuntime()
        runtime.saved = testAgentConfig().copy(apiEnabled = true)
        val (port, _) = startServer(runtime)
        val body = """{"capture_short_side":900,"announce_steps":true,"max_steps":128}"""
        val response = rawRequest(port, "POST", "/v1/settings", body)
        assertEquals(200, response.first)

        val auditFile = File(auditRoot, ApiAuditLog.FILE_NAME)
        val rows = auditFile.readLines().filter { it.isNotBlank() }.map { JSONObject(it) }
        val changes = rows.filter { it.optJSONObject("extra")?.optString("change")?.isNotEmpty() == true }
        assertEquals(3, changes.size)
        val expected = mapOf(
            "capture_short_side" to ("720" to "900"),
            "announce_steps" to ("false" to "true"),
            "max_steps" to ("256" to "128"),
        )
        expected.forEach { (field, values) ->
            val row = changes.single { it.getJSONObject("extra").getString("change") == field }
            assertEquals("POST", row.getString("method"))
            assertEquals("/v1/settings", row.getString("path"))
            assertEquals(values.first, row.getJSONObject("extra").getString("old"))
            assertEquals(values.second, row.getJSONObject("extra").getString("new"))
            assertEquals("api:127.0.0.1", row.getJSONObject("extra").getString("source"))
        }
        assertFalse("变更审计不得记录请求体正文", rows.any { it.toString().contains("\"capture_short_side\":900") })
        val auditResponse = request(port, "GET", "/v1/audit?limit=50")
        assertEquals(200, auditResponse.first)
        val entries = JSONObject(auditResponse.second).getJSONArray("entries")
        val exposed = (0 until entries.length()).map { entries.getJSONObject(it) }
            .filter { it.optJSONObject("extra")?.optString("change")?.isNotEmpty() == true }
        assertEquals(3, exposed.size)
        assertTrue(exposed.all { it.getString("method") == "POST" })
        assertEquals(
            setOf("capture_short_side", "announce_steps", "max_steps"),
            exposed.map { it.getJSONObject("extra").getString("change") }.toSet(),
        )

        // 再次 POST 相同值：200 但不新增变更审计行。
        val noop = rawRequest(port, "POST", "/v1/settings", body)
        assertEquals(200, noop.first)
        val after = auditFile.readLines().filter { it.isNotBlank() }.map { JSONObject(it) }
            .filter { it.optJSONObject("extra")?.optString("change")?.isNotEmpty() == true }
        assertEquals("未变化字段不得产生冗余变更记录", 3, after.size)
    }

    @Test
    fun `http rate limit returns 429 and audits the limited request`() {
        val (port, _) = startServer(maxRequestsPerWindow = 2)
        assertEquals(200, request(port, "GET", "/v1/health").first)
        assertEquals(200, request(port, "GET", "/v1/health").first)
        assertEquals(429, request(port, "GET", "/v1/health").first)

        val auditFile = File(auditRoot, ApiAuditLog.FILE_NAME)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline && (!auditFile.isFile || !auditFile.readText(Charsets.UTF_8).contains("\"status\":429"))) {
            Thread.sleep(10)
        }
        assertTrue(auditFile.isFile)
        assertTrue(auditFile.readText(Charsets.UTF_8).contains("\"status\":429"))
    }

    @Test
    fun `typed busy and risk errors map to 409 and 403 regardless of reason wording`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)

        // reason 文案故意不含旧前缀：仍须按类型化 BUSY 码回 409。
        runtime.nextExecuteResult = ExecutionResult(
            ok = false,
            reason = "执行槽被占用",
            error = com.obot.app.agent.ActionError(com.obot.app.agent.ActionErrorCode.BUSY, "执行槽被占用"),
        )
        val busy = request(port, "POST", "/v1/actions/tap", """{"x":10,"y":20}""")
        assertEquals(409, busy.first)
        assertEquals("BUSY", JSONObject(busy.second).getString("error_code"))

        // reason 文案故意带旧 409 前缀：按类型化 RISK_BLOCKED 必须回 403 而非被文案误导。
        runtime.nextExecuteResult = ExecutionResult(
            ok = false,
            reason = "已有任务或原子操作在执行，请先等待或急停",
            error = com.obot.app.agent.ActionError(com.obot.app.agent.ActionErrorCode.RISK_BLOCKED, "风险拦截"),
        )
        val risk = request(port, "POST", "/v1/actions/tap", """{"x":10,"y":20}""")
        assertEquals(403, risk.first)
        assertEquals("RISK_BLOCKED", JSONObject(risk.second).getString("error_code"))
    }

    @Test
    fun `busy runtime log clear is rejected and legacy aliases remain absent`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        assertEquals(200, request(port, "GET", "/v1/runtime-logs/log-1").first)

        runtime.busy = true
        val blocked = rawRequest(port, "DELETE", "/v1/runtime-logs")
        assertEquals(409, blocked.first)
        assertEquals("BUSY", JSONObject(blocked.second).getString("error_code"))
        assertEquals(0, runtime.clearLogsCalls)

        // 非法子路径仍不登记（清空只走 DELETE /v1/runtime-logs）。
        assertEquals(404, rawRequest(port, "POST", "/v1/runtime-logs/clear", "{}").first)
        assertEquals(404, rawRequest(port, "DELETE", "/v1/runtime-logs/clear").first)

        val after = request(port, "GET", "/v1/runtime-logs/log-1")
        assertEquals(200, after.first)
        assertTrue(after.second.contains("steps_jsonl"))
    }

    @Test
    fun `every registered route rejects an unregistered method with 405`() {
        val (port, _) = startServer()
        OpenApiController.ROUTE_SPECS.forEach { spec ->
            val concrete = spec.template.replace("{task_id}", "log-1").replace("{id}", "p1").replace("{step}", "1")
            // 路由表允许 PUT 的端点（/v1/memory）改用 PATCH 探针，仍验证「未登记方法一律 405」。
            val method = if ("PUT" !in spec.methods) "PUT" else "PATCH"
            val response = rawRequest(port, method, concrete, "{}")
            assertEquals("$method $concrete 应为 405，实际 ${response.first}", 405, response.first)
        }
        assertEquals(200, request(port, "GET", "/v1/tasks/current").first)
    }

    @Test
    fun `server manager rebinds on port change and keeps zero auth`() {
        val firstPort = freePort()
        val secondPort = freePort()
        val runtime = FakeRuntime()
        val controller = OpenApiController(runtime)
        manager = OpenApiServerManager()
        auditRoot = File.createTempFile("obot-api-rotate", "").also { it.delete(); it.mkdirs() }

        assertTrue(manager!!.apply(true, firstPort, controller, auditRoot))
        assertEquals(200, request(firstPort, "GET", "/v1/health").first)

        // 端口变化触发服务端重建，新端口同样零鉴权。
        assertTrue(manager!!.apply(true, secondPort, controller, auditRoot))
        assertEquals(200, request(secondPort, "GET", "/v1/health").first)
        val oldClosed = runCatching {
            Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", firstPort), 200) }
        }.isFailure
        assertTrue(oldClosed)
    }

    @Test
    fun `disabled manager never listens and enabling binds then frees the port`() {
        val port = freePort()
        val runtime = FakeRuntime()
        val controller = OpenApiController(runtime)
        manager = OpenApiServerManager()
        auditRoot = File.createTempFile("obot-api-manager", "").also { it.delete(); it.mkdirs() }
        assertTrue(manager!!.apply(false, port, controller, auditRoot))
        assertFalse(manager!!.isRunning())
        val refused = runCatching {
            Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 200) }
        }.isFailure
        assertTrue(refused)

        assertTrue(manager!!.apply(true, port, controller, auditRoot))
        assertTrue(manager!!.isRunning())
        assertEquals(200, request(port, "GET", "/v1/health").first)
        manager!!.stop()
        assertFalse(manager!!.isRunning())
        val freed = runCatching {
            Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 200) }
        }.isFailure
        assertTrue(freed)
    }

    @Test
    fun `full task lifecycle exposes status notebook reply stop and runtime log linkage`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        val created = request(port, "POST", "/v1/tasks", """{"goal":"打开表单并提交"}""")
        assertEquals(202, created.first)
        val taskId = JSONObject(created.second).getString("task_id")
        assertTrue(JSONObject(created.second).getString("status") == "running")

        val conflict = request(port, "POST", "/v1/actions/tap", """{"x":10,"y":20}""")
        assertEquals(409, conflict.first)
        assertEquals(200, request(port, "GET", "/v1/tasks/$taskId").first)

        runtime.finish("ask_user", "请确认城市")
        val asking = JSONObject(request(port, "GET", "/v1/tasks/$taskId").second)
        assertEquals("ask_user", asking.getString("status"))
        assertEquals("请确认城市", asking.getString("pending_question"))

        val replied = request(port, "POST", "/v1/tasks/$taskId/reply", """{"answer":"北京"}""")
        assertEquals(202, replied.first)
        runtime.onFollowUp!!.invoke(ApiTaskResult("finished", 3, "已提交", notes = listOf("城市=北京"), runtimeLogId = "log-1"))
        val finished = JSONObject(request(port, "GET", "/v1/tasks/$taskId").second)
        assertEquals("finished", finished.getString("status"))
        assertEquals("已提交", finished.getString("reply"))
        assertEquals("log-1", finished.getString("runtime_log_id"))
        assertEquals("城市=北京", finished.getJSONArray("notes").getString(0))

        val logs = request(port, "GET", "/v1/runtime-logs")
        assertEquals(200, logs.first)
        assertTrue(logs.second.contains("log-1"))
        val steps = request(port, "GET", "/v1/runtime-logs/log-1")
        assertTrue(steps.second.contains("steps.jsonl") || steps.second.contains("kind"))
        val jpeg = request(port, "GET", "/v1/runtime-logs/log-1/screenshots/1")
        assertEquals(200, jpeg.first)
        assertEquals("image/jpeg", jpeg.third)
        assertEquals(3, jpeg.second.length)
    }

    @Test
    fun `reply after irreversible confirmation expiry terminalizes task as blocked_decision`() {
        // t0162：续跑被拒且过期标记为真时任务终态化（t0112 f0012 直达）
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        val taskId = JSONObject(
            request(port, "POST", "/v1/tasks", """{"goal":"删除旧文件"}""").second,
        ).getString("task_id")
        runtime.finish("ask_user", "尚未得到你的明确授权")

        runtime.followUpAccepted = false
        runtime.expiredFlag = true
        val replied = request(port, "POST", "/v1/tasks/$taskId/reply", """{"answer":"确认删除"}""")
        assertEquals(409, replied.first)

        val task = JSONObject(request(port, "GET", "/v1/tasks/$taskId").second)
        assertEquals("blocked_decision", task.getString("status"))
        assertEquals("不可逆操作确认已过期", task.getString("blocked_reason"))
        assertFalse(task.isNull("finished_at_ms"))
    }

    @Test
    fun `reply busy rejection keeps ask_user retryable when not expired`() {
        // t0162：忙碌等拒绝不终态化，任务保留 ask_user 可重试（t0112 f0012 直达）
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        val taskId = JSONObject(
            request(port, "POST", "/v1/tasks", """{"goal":"打开表单"}""").second,
        ).getString("task_id")
        runtime.finish("ask_user", "请确认城市")

        runtime.followUpAccepted = false
        runtime.expiredFlag = false
        val rejected = request(port, "POST", "/v1/tasks/$taskId/reply", """{"answer":"北京"}""")
        assertEquals(409, rejected.first)
        val asking = JSONObject(request(port, "GET", "/v1/tasks/$taskId").second)
        assertEquals("ask_user", asking.getString("status"))
        assertEquals("请确认城市", asking.getString("pending_question"))

        runtime.followUpAccepted = true
        val retried = request(port, "POST", "/v1/tasks/$taskId/reply", """{"answer":"北京"}""")
        assertEquals(202, retried.first)
    }

    @Test
    fun `stop is exempt from the execution lock and immediately releases it`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        val taskId = JSONObject(
            request(port, "POST", "/v1/tasks", """{"goal":"长任务"}""").second,
        ).getString("task_id")
        assertEquals(409, request(port, "POST", "/v1/actions/tap", """{"x":1,"y":1}""").first)
        assertEquals(200, request(port, "GET", "/v1/tasks/$taskId").first)
        assertEquals(200, request(port, "POST", "/v1/tasks/$taskId/stop").first)
        assertEquals("stopped", JSONObject(request(port, "GET", "/v1/tasks/$taskId").second).getString("status"))
        assertEquals(200, request(port, "POST", "/v1/actions/back").first)
        assertEquals(1, runtime.stops)
    }

    @Test
    fun `atomic routes cover tap long press swipe type key launch back and home`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        assertEquals(200, request(port, "POST", "/v1/actions/tap", """{"x":10,"y":20}""").first)
        assertEquals(200, request(port, "POST", "/v1/actions/long_press", """{"x":10,"y":20,"duration_ms":800}""").first)
        assertEquals(200, request(port, "POST", "/v1/actions/swipe", """{"direction":"up","magnitude":"short"}""").first)
        assertEquals(200, request(port, "POST", "/v1/actions/type", """{"text":"hello","clear_first":true,"submit":true,"x":500,"y":600}""").first)
        assertEquals(200, request(port, "POST", "/v1/actions/key", """{"combo":"enter"}""").first)
        assertEquals(200, request(port, "POST", "/v1/actions/launch", """{"package":"com.obot.testapp"}""").first)
        assertEquals(200, request(port, "POST", "/v1/actions/back").first)
        assertEquals(200, request(port, "POST", "/v1/actions/home").first)
        // duration_ms 上限与固件 kSwipeMsMax 一致：2500ms 属合法区间并原样下发，
        // 5001ms 仍在 API 边界外被拒。
        assertEquals(
            200,
            request(port, "POST", "/v1/actions/swipe", """{"x1":10,"y1":20,"x2":10,"y2":900,"duration_ms":2500}""").first,
        )
        assertEquals(2500, (runtime.actions.last() as AgentAction.Swipe).durationMs)
        assertEquals(
            400,
            request(port, "POST", "/v1/actions/swipe", """{"x1":10,"y1":20,"x2":10,"y2":900,"duration_ms":5001}""").first,
        )
        assertEquals(9, runtime.atomicCalls)
        assertTrue(runtime.actions[3] is AgentAction.Type)
        val typed = runtime.actions[3] as AgentAction.Type
        assertEquals(500, typed.resolvedTargetX)
        assertEquals(true, typed.clearFirst)
        assertEquals(true, typed.submit)
    }

    @Test
    fun `app self management endpoints dispatch settings profiles history speech and connection`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        assertEquals(200, request(port, "GET", "/v1/peripheral").first)
        assertEquals(200, request(port, "POST", "/v1/peripheral/connect", """{"token":"hid"}""").first)
        assertEquals(202, request(port, "POST", "/v1/peripheral/firmware-upgrade", """{"token":"hid"}""").first)
        assertEquals(1, runtime.firmwareUpgradeCalls)
        runtime.busy = true
        assertEquals(409, request(port, "POST", "/v1/peripheral/firmware-upgrade", """{"token":"hid"}""").first)
        runtime.busy = false
        assertEquals(200, request(port, "GET", "/v1/wake-words").first)
        assertEquals(200, request(port, "POST", "/v1/wake-words/select", """{"word_id":"hi"}""").first)
        assertEquals(200, request(port, "POST", "/v1/speech", """{"text":"你好"}""").first)
        assertEquals(200, request(port, "POST", "/v1/voice/listen").first)
        assertEquals(200, request(port, "DELETE", "/v1/history").first)
        assertTrue(runtime.historyCleared)

        val settings = request(port, "GET", "/v1/settings")
        assertEquals(200, settings.first)
        assertFalse(settings.second.contains("api_token\""))
        val patched = request(
            port,
            "POST",
            "/v1/settings",
            """{"scope_mode":"DEV_TEST","announce_steps":true,"max_steps":12}""",
        )
        assertEquals(200, patched.first)
        assertEquals(12, runtime.saved!!.maxSteps)
        assertEquals(true, runtime.saved!!.announceSteps)

        val profiles = request(port, "GET", "/v1/vlm-profiles")
        assertEquals(200, profiles.first)
        assertTrue(profiles.second.contains("active_profile_id"))
        val created = request(
            port,
            "POST",
            "/v1/vlm-profiles",
            """{"display_name":"p","base_url":"https://vlm.example.com","api_key":"k","model":"m"}""",
        )
        assertEquals(200, created.first)
        assertTrue(created.second.contains("\"id\""))
        assertEquals(200, request(port, "POST", "/v1/vlm-profiles/${runtime.saved!!.vlmProfiles.last().id}/probe").first)
        val profileId = runtime.saved!!.vlmProfiles.last().id
        assertEquals(200, request(port, "DELETE", "/v1/vlm-profiles/$profileId").first)
        assertTrue(runtime.saved!!.vlmProfiles.none { it.id == profileId })
    }

    @Test
    fun `oversized body is rejected and audit log never records the request body`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime, maxBodyBytes = 64)
        val response = request(port, "POST", "/v1/tasks", """{"goal":"${"a".repeat(200)}"}""")
        assertEquals(413, response.first)
        val auditFile = File(auditRoot, ApiAuditLog.FILE_NAME)
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
        while (!auditFile.isFile && System.nanoTime() < deadline) Thread.sleep(10)
        val audit = auditFile.readText(Charsets.UTF_8)
        assertTrue(audit.contains("\"status\":413"))
        assertFalse(audit.contains("aaaa"))
        assertTrue(audit.contains("tasks"))
    }

    @Test
    fun `media upload declared length over 50MiB is rejected before body read`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 2_000)
            socket.soTimeout = 3_000
            val head = buildString {
                append("POST /v1/media HTTP/1.1\r\n")
                append("Host: 127.0.0.1\r\n")
                append("Content-Type: image/jpeg\r\n")
                append("Content-Length: ").append(50L * 1024 * 1024 + 1).append("\r\n")
                append("Connection: close\r\n\r\n")
            }
            socket.getOutputStream().apply {
                write(head.toByteArray(Charsets.UTF_8))
                flush()
            }
            val raw = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            val status = raw.substringBefore("\r\n").split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            assertEquals(413, status)
        }
    }

    @Test
    fun `file upload declared length over 256MiB is rejected before body read`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 2_000)
            socket.soTimeout = 3_000
            val head = buildString {
                append("POST /v1/files HTTP/1.1\r\n")
                append("Host: 127.0.0.1\r\n")
                append("Content-Type: application/zip\r\n")
                append("X-File-Name: big.zip\r\n")
                append("Content-Length: ").append(256L * 1024 * 1024 + 1).append("\r\n")
                append("Connection: close\r\n\r\n")
            }
            socket.getOutputStream().apply {
                write(head.toByteArray(Charsets.UTF_8))
                flush()
            }
            val raw = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            val status = raw.substringBefore("\r\n").split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            assertEquals(413, status)
        }
    }

    @Test
    fun `server stop closes in-flight upload connections`() {
        val runtime = FakeRuntime()
        runtime.uploadStarted = CountDownLatch(1)
        val (port, server) = startServer(runtime)
        Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 2_000)
            socket.soTimeout = 3_000
            val head = buildString {
                append("POST /v1/files HTTP/1.1\r\n")
                append("Host: 127.0.0.1\r\n")
                append("Content-Type: application/octet-stream\r\n")
                append("X-File-Name: inflight.bin\r\n")
                append("Content-Length: ").append(10 * 1024 * 1024).append("\r\n")
                append("Connection: close\r\n\r\n")
            }
            socket.getOutputStream().apply {
                write(head.toByteArray(Charsets.UTF_8))
                write(byteArrayOf(1, 2, 3))
                flush()
            }
            assertTrue("上传应已进入拷贝", runtime.uploadStarted!!.await(5, TimeUnit.SECONDS))
            server.stop()
            val terminated = try {
                socket.getInputStream().read() == -1
            } catch (_: java.net.SocketTimeoutException) {
                false
            } catch (_: Exception) {
                true
            }
            assertTrue("stop() 应关闭在途连接", terminated)
        }
        val refused = try {
            Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 1_000) }
            false
        } catch (_: Exception) {
            true
        }
        assertTrue("stop() 后监听应拒绝新连", refused)
    }

    @Test
    fun `rate limiter rejects excess requests within the window`() {
        var now = 0L
        val limiter = ApiRateLimiter(maxRequests = 2, windowMs = 1_000, clock = { now })
        assertTrue(limiter.allow("a"))
        assertTrue(limiter.allow("a"))
        assertFalse(limiter.allow("a"))
        assertTrue(limiter.allow("b"))
        now = 1_001
        assertTrue(limiter.allow("a"))
    }

    @Test
    fun `runtime log detail lists screenshot steps without reading jpeg bytes`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        val detail = request(port, "GET", "/v1/runtime-logs/log-1")
        assertEquals(200, detail.first)
        val body = JSONObject(detail.second)
        assertEquals(1, body.getJSONArray("screenshot_steps").length())
        assertEquals(1, body.getJSONArray("screenshot_steps").getInt(0))
        assertEquals("{\"kind\":\"step\"}\n", body.getString("steps_jsonl"))
        assertEquals(0, runtime.logReader.readTaskCalls)
        assertEquals(1, runtime.logReader.readTaskMetaCalls)

        assertEquals(404, request(port, "GET", "/v1/runtime-logs/missing").first)
    }

    @Test
    fun `observation endpoint returns elements and only embeds screenshots when requested`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)

        val plain = request(port, "GET", "/v1/observation")
        assertEquals(200, plain.first)
        val plainBody = JSONObject(plain.second)
        assertTrue(plainBody.getString("elements").contains("提交"))
        assertEquals(1080, plainBody.getInt("width"))
        assertTrue(plainBody.isNull("screenshot_base64"))
        assertFalse(runtime.lastObservationIncludeScreenshot)

        val shot = request(port, "GET", "/v1/observation?include_screenshot=true")
        assertEquals(200, shot.first)
        assertEquals("ZmFrZQ==", JSONObject(shot.second).getString("screenshot_base64"))
        assertTrue(runtime.lastObservationIncludeScreenshot)

        val explicitOff = request(port, "GET", "/v1/observation?include_screenshot=false")
        assertTrue(JSONObject(explicitOff.second).isNull("screenshot_base64"))
        assertEquals(3, runtime.observationCalls)
        assertEquals(405, request(port, "POST", "/v1/observation", "{}").first)
    }

    @Test
    fun `activate endpoint switches the persisted active profile and rejects unknown ids`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        val created = request(
            port,
            "POST",
            "/v1/vlm-profiles",
            """{"display_name":"p","base_url":"https://vlm.example.com","api_key":"k","model":"m"}""",
        )
        assertEquals(200, created.first)
        val profileId = runtime.saved!!.vlmProfiles.last().id

        val activated = request(port, "POST", "/v1/vlm-profiles/$profileId/activate")
        assertEquals(200, activated.first)
        assertEquals(profileId, JSONObject(activated.second).getString("active_profile_id"))
        assertEquals(profileId, runtime.saved!!.activeVlmProfileId)

        assertEquals(404, request(port, "POST", "/v1/vlm-profiles/unknown/activate").first)
    }

    @Test
    fun `peripheral unpair and disconnect dispatch the dedicated runtime calls`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        val unpair = request(port, "POST", "/v1/peripheral/unpair")
        assertEquals(200, unpair.first)
        assertTrue(JSONObject(unpair.second).getBoolean("ok"))
        assertEquals(1, runtime.unpairCalls)
        assertEquals(200, request(port, "POST", "/v1/peripheral/disconnect").first)
        assertEquals(1, runtime.disconnectCalls)
    }

    @Test
    fun `history query returns retained task entries over http`() {
        val runtime = FakeRuntime()
        runtime.localTasks += JSONObject()
            .put("task_id", "local-1")
            .put("goal", "查看历史")
            .put("status", "finished")
        val (port, _) = startServer(runtime)
        val history = request(port, "GET", "/v1/history")
        assertEquals(200, history.first)
        val tasks = JSONObject(history.second).getJSONArray("tasks")
        assertEquals(1, tasks.length())
        assertEquals("local-1", tasks.getJSONObject(0).getString("task_id"))
        assertEquals("查看历史", tasks.getJSONObject(0).getString("goal"))
    }

    @Test
    fun `global stop endpoint stops every running task and releases the gate`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        val taskId = JSONObject(
            request(port, "POST", "/v1/tasks", """{"goal":"长任务"}""").second,
        ).getString("task_id")
        val stopped = request(port, "POST", "/v1/tasks/stop")
        assertEquals(200, stopped.first)
        val body = JSONObject(stopped.second)
        assertTrue(body.getBoolean("stopped"))
        assertEquals(12L, body.getLong("elapsed_ms"))
        assertEquals("stopped", JSONObject(request(port, "GET", "/v1/tasks/$taskId").second).getString("status"))
        assertEquals(1, runtime.stops)
        assertEquals(200, request(port, "POST", "/v1/actions/back").first)
    }

    @Test
    fun `busy execution rejects new tasks and follow up replies with conflict`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        val taskId = JSONObject(
            request(port, "POST", "/v1/tasks", """{"goal":"等待追问"}""").second,
        ).getString("task_id")

        assertEquals(409, request(port, "POST", "/v1/tasks", """{"goal":"第二个任务"}""").first)

        runtime.finish("ask_user", "请确认城市")
        // 端侧仍有原子操作占用：追问回复不得抢占执行锁。
        runtime.busy = true
        assertEquals(409, request(port, "POST", "/v1/tasks/$taskId/reply", """{"answer":"北京"}""").first)

        runtime.busy = false
        assertEquals(202, request(port, "POST", "/v1/tasks/$taskId/reply", """{"answer":"北京"}""").first)
    }

    @Test
    fun `atomic occupancy rejects tasks and other atomics while read only endpoints stay available`() {
        val runtime = FakeRuntime()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        runtime.executeStarted = started
        runtime.executeGate = release
        val (port, _) = startServer(runtime)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val inFlight = executor.submit<Triple<Int, String, String>> {
                request(port, "POST", "/v1/actions/tap", """{"x":10,"y":20}""")
            }
            assertTrue("原子操作应开始执行", started.await(5, TimeUnit.SECONDS))

            assertEquals(409, request(port, "POST", "/v1/tasks", """{"goal":"并发任务"}""").first)
            assertEquals(409, request(port, "POST", "/v1/actions/back").first)

            assertEquals(200, request(port, "GET", "/v1/settings").first)
            assertEquals(200, request(port, "GET", "/v1/history").first)
            assertEquals(200, request(port, "GET", "/v1/runtime-logs").first)
            assertEquals(200, request(port, "GET", "/v1/runtime-logs/log-1").first)
            assertEquals(200, request(port, "GET", "/v1/runtime-logs/log-1/screenshots/1").first)
            val health = request(port, "GET", "/v1/health")
            assertEquals(200, health.first)
            assertTrue(JSONObject(health.second).getBoolean("busy"))

            release.countDown()
            assertEquals(200, inFlight.get(5, TimeUnit.SECONDS).first)
            assertEquals(1, runtime.atomicCalls)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `concurrent atomic requests accept exactly one execution`() {
        val runtime = FakeRuntime()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        runtime.executeStarted = started
        runtime.executeGate = release
        val (port, _) = startServer(runtime)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val go = CountDownLatch(1)
            val futures = (1..2).map {
                executor.submit<Triple<Int, String, String>> {
                    go.await(5, TimeUnit.SECONDS)
                    request(port, "POST", "/v1/actions/tap", """{"x":10,"y":20}""")
                }
            }
            go.countDown()
            assertTrue("应有一个原子操作进入执行", started.await(5, TimeUnit.SECONDS))
            assertEquals(409, request(port, "POST", "/v1/actions/long_press", """{"x":1,"y":1}""").first)
            // 先确认另一个并发请求也已命中服务器并被 409 拒绝，再放行持有执行槽的请求，
            // 避免慢速调度下第二条线程尚未进栈前门闩已被提前释放。
            val loserDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (futures.none { it.isDone } && System.nanoTime() < loserDeadline) {
                Thread.sleep(5)
            }
            assertTrue("第二个并发原子请求应在放行前即被 409 拒绝", futures.any { it.isDone })
            release.countDown()
            val statuses = futures.map { it.get(5, TimeUnit.SECONDS).first }.sorted()
            assertEquals(listOf(200, 409), statuses)
            assertEquals(1, runtime.atomicCalls)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `failed atomic acquire never releases the in flight atomic latch`() {
        val runtime = FakeRuntime()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        runtime.executeStarted = started
        runtime.executeGate = release
        val (port, _) = startServer(runtime)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val inFlight = executor.submit<Triple<Int, String, String>> {
                request(port, "POST", "/v1/actions/tap", """{"x":10,"y":20}""")
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            // 第二个原子操作 tryAcquire 失败；它绝不能顺手释放第一个持有者的门闩。
            assertEquals(409, request(port, "POST", "/v1/actions/back").first)
            assertEquals(409, request(port, "POST", "/v1/tasks", """{"goal":"抢占"}""").first)
            release.countDown()
            assertEquals(200, inFlight.get(5, TimeUnit.SECONDS).first)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `overloaded server rejects excess connections instead of queueing them unbounded`() {
        val runtime = FakeRuntime()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        runtime.executeStarted = started
        runtime.executeGate = release
        val (port, created) = startServer(runtime, maxWorkers = 1, maxQueuedConnections = 0)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val inFlight = executor.submit<Triple<Int, String, String>> {
                request(port, "POST", "/v1/actions/tap", """{"x":10,"y":20}""")
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val rejected = request(port, "GET", "/v1/health")
            assertEquals(503, rejected.first)
            assertTrue(created.rejectedConnections >= 1)
            release.countDown()
            assertEquals(200, inFlight.get(5, TimeUnit.SECONDS).first)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `idle listener survives repeated accept timeouts and keeps serving`() {
        val (port, created) = startServer()
        // 空闲 4.2s 覆盖至少 4 次 1s accept 超时心跳，慢机器也留足余量（旧实现约 3s 自停）。
        Thread.sleep(4_200L)
        assertTrue("空闲超过 accept 超时必须继续监听", created.isRunning())
        assertEquals(200, request(port, "GET", "/v1/health").first)
        assertTrue(created.boundPort > 0)
        assertEquals(200, request(port, "GET", "/v1/health").first)
    }

    @Test
    fun `accept failure stops advertising a running listener`() {
        auditRoot = File.createTempFile("obot-api-accept", "").let { file ->
            file.delete()
            File(file.parentFile, file.name + "-dir")
        }
        val controller = OpenApiController(FakeRuntime())
        val created = OpenApiHttpServer(
            controller = controller,
            auditLog = ApiAuditLog(auditRoot),
            rateLimiter = ApiRateLimiter(maxRequests = 1_000),
            serverSocketProvider = { FailingAcceptServerSocket() },
        )
        server = created
        assertTrue(created.start(freePort(), "127.0.0.1"))
        // 启动返回后 running/boundPort 应原子发布（先 boundPort 后 running），在失败累积前即可见。
        assertTrue(created.isRunning())
        assertTrue(created.boundPort > 0)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (created.isRunning() && System.nanoTime() < deadline) Thread.sleep(10)
        assertFalse("accept 持续失败后不得继续对外宣称监听中", created.isRunning())
        assertEquals(0, created.boundPort)
    }

    @Test
    fun `accept failure counter resets on idle timeout heartbeat`() {
        auditRoot = File.createTempFile("obot-api-accept-reset", "").let { file ->
            file.delete()
            File(file.parentFile, file.name + "-dir")
        }
        val socket = ScriptedAcceptServerSocket()
        val created = OpenApiHttpServer(
            controller = OpenApiController(FakeRuntime()),
            auditLog = ApiAuditLog(auditRoot),
            rateLimiter = ApiRateLimiter(maxRequests = 1_000),
            serverSocketProvider = { socket },
        )
        server = created
        assertTrue(created.start(freePort(), "127.0.0.1"))
        // 脚本：fail,(timeout x3),fail,(timeout x3),fail —— 若空闲超时不归零计数，
        // 第三次 fail 后即累计 3 次停监听；归零后全程仍在监听。
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!socket.scriptExhausted() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(socket.scriptExhausted())
        Thread.sleep(600L)
        assertTrue("空闲心跳后历史瞬时故障不得累计停监听", created.isRunning())
        assertTrue(created.boundPort > 0)
        created.stop()
        assertFalse(created.isRunning())
    }

    @Test
    fun `minimal mode global stop is reachable over http and bypasses exhausted rate limit`() {
        val runtime = FakeRuntime()
        runtime.minimalMode = true
        val (port, _) = startServer(runtime, maxRequestsPerWindow = 1)

        // 极简模式语音端点 501（消耗唯一配额），正常请求随后 429，但全局急停豁免限流仍 200。
        val voice = request(port, "POST", "/v1/voice/listen", """{"timeout_ms":8000}""")
        assertEquals(501, voice.first)
        assertEquals("UNSUPPORTED_IN_MINIMAL_MODE", JSONObject(voice.second).getString("error_code"))
        assertEquals(429, request(port, "GET", "/v1/health").first)
        val stop = request(port, "POST", "/v1/tasks/stop")
        assertEquals(200, stop.first)
        assertTrue(JSONObject(stop.second).getBoolean("stopped"))
        assertEquals(1, runtime.stops)
    }

    @Test
    fun `full mode voice listen rejects invalid timeout with 400 and maps busy to 409`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        val invalid = request(port, "POST", "/v1/voice/listen", """{"timeout_ms":15001}""")
        assertEquals(400, invalid.first)
        assertEquals(0, runtime.listenCalls)

        runtime.listenResult = ApiVoiceListenResult.Busy
        val busy = request(port, "POST", "/v1/voice/listen", """{"timeout_ms":8000}""")
        assertEquals(409, busy.first)
        assertEquals("VOICE_LISTEN_BUSY", JSONObject(busy.second).getString("error_code"))
        assertEquals(1, runtime.listenCalls)
    }

    @Test
    fun `clipboard read failures surface as typed http errors over socket`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)

        runtime.clipboardReadResult = ApiClipboardReadResult.Locked
        val locked = request(port, "GET", "/v1/clipboard")
        assertEquals(403, locked.first)
        assertEquals("CLIPBOARD_LOCKED", JSONObject(locked.second).getString("error_code"))

        runtime.clipboardReadResult = ApiClipboardReadResult.TimedOut
        val timeout = request(port, "GET", "/v1/clipboard")
        assertEquals(408, timeout.first)
        assertEquals("CLIPBOARD_TIMEOUT", JSONObject(timeout.second).getString("error_code"))

        runtime.clipboardReadResult = ApiClipboardReadResult.Unavailable("系统拦截聚焦")
        val unavailable = request(port, "GET", "/v1/clipboard")
        assertEquals(503, unavailable.first)
        assertEquals("CLIPBOARD_UNAVAILABLE", JSONObject(unavailable.second).getString("error_code"))

        runtime.clipboardReadResult = ApiClipboardReadResult.Busy
        val busyResult = request(port, "GET", "/v1/clipboard")
        assertEquals(409, busyResult.first)
        assertEquals("BUSY", JSONObject(busyResult.second).getString("error_code"))

        // 后台读取需要聚焦且执行槽忙碌：控制器门闩直接 409，不返回伪空 text:null。
        runtime.clipboardReadResult = ApiClipboardReadResult.Read("不应被读取")
        runtime.clipboardNeedsFocus = true
        runtime.busy = true
        val gateBusy = request(port, "GET", "/v1/clipboard")
        assertEquals(409, gateBusy.first)
        assertEquals("BUSY", JSONObject(gateBusy.second).getString("error_code"))
        assertFalse(JSONObject(gateBusy.second).getBoolean("ok"))
    }

    @Test
    fun `global stop releases the gate while an atomic action is in flight`() {
        val runtime = FakeRuntime()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        runtime.executeStarted = started
        runtime.executeGate = release
        val (port, _) = startServer(runtime)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val inFlight = executor.submit<Triple<Int, String, String>> {
                request(port, "POST", "/v1/actions/tap", """{"x":10,"y":20}""")
            }
            assertTrue("原子操作应进入执行中", started.await(5, TimeUnit.SECONDS))

            val stopped = request(port, "POST", "/v1/tasks/stop")
            assertEquals(200, stopped.first)
            assertEquals(1, runtime.stops)

            // 原子仍在途时先探门闩：急停的 forceRelease 必须已释放执行槽，
            // 新任务此时可受理（202）；删掉 forceRelease 则仍被在途原子占用而回 409。
            val probe = request(port, "POST", "/v1/tasks", """{"goal":"停后新任务"}""")
            assertEquals(202, probe.first)
            val probeTaskId = JSONObject(probe.second).getString("task_id")

            release.countDown()
            assertEquals(200, inFlight.get(5, TimeUnit.SECONDS).first)
            runtime.finish("finished", "探针任务完成")
            assertEquals("finished", JSONObject(request(port, "GET", "/v1/tasks/$probeTaskId").second).getString("status"))
            assertEquals(200, request(port, "POST", "/v1/actions/back").first)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `vlm profile responses never echo the stored api key in clear`() {
        val runtime = FakeRuntime()
        val (port, _) = startServer(runtime)
        val created = request(
            port,
            "POST",
            "/v1/vlm-profiles",
            """{"display_name":"p","base_url":"https://vlm.example.com","api_key":"plain-secret-key","model":"m"}""",
        )
        assertEquals(200, created.first)
        assertFalse(created.second.contains("plain-secret-key"))
        assertTrue(JSONObject(created.second).getJSONObject("profile").getBoolean("api_key_configured"))

        val listed = request(port, "GET", "/v1/vlm-profiles")
        assertEquals(200, listed.first)
        assertFalse(listed.second.contains("plain-secret-key"))
        val profile = JSONObject(listed.second).getJSONArray("profiles").getJSONObject(0)
        assertTrue(profile.getBoolean("api_key_configured"))
        assertFalse(profile.has("api_key"))
    }

    private class FailingAcceptServerSocket : ServerSocket() {
        @Volatile private var bound: Int = 0
        override fun bind(endpoint: SocketAddress?, backlog: Int) {
            bound = (endpoint as? java.net.InetSocketAddress)?.port ?: 0
        }
        override fun getLocalPort(): Int = bound
        override fun accept(): Socket = throw SocketException("accept failure simulation")
    }

    private class ScriptedAcceptServerSocket : ServerSocket() {
        @Volatile private var bound: Int = 0
        private val script = ArrayDeque(
            listOf(
                "fail", "timeout", "timeout", "timeout",
                "fail", "timeout", "timeout", "timeout",
                "fail",
            ),
        )

        override fun bind(endpoint: SocketAddress?, backlog: Int) {
            bound = (endpoint as? java.net.InetSocketAddress)?.port ?: 0
        }

        override fun getLocalPort(): Int = bound

        override fun accept(): Socket {
            val step = synchronized(script) { if (script.isEmpty()) null else script.removeFirst() }
            return when (step) {
                "fail" -> throw SocketException("scripted accept failure")
                "timeout" -> {
                    Thread.sleep(30L)
                    throw java.net.SocketTimeoutException("scripted idle heartbeat")
                }
                else -> {
                    Thread.sleep(50L)
                    throw java.net.SocketTimeoutException("idle")
                }
            }
        }

        fun scriptExhausted(): Boolean = synchronized(script) { script.isEmpty() }
    }
}
