package com.obot.app.api

import com.obot.app.agent.AgentAction
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.DeviceIdentity
import com.obot.app.agent.ExecutionLimitMode
import com.obot.app.agent.ExecutionResult
import com.obot.app.agent.SemanticSwipePlanner
import com.obot.app.agent.SwipeDirection
import com.obot.app.agent.SwipeMagnitude
import com.obot.app.agent.VlmProfile
import com.obot.app.agent.VlmTemplate
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/** 极简全局执行互斥：同一时刻仅一个任务或一个原子操作持有。 */
internal class ApiExecutionGate {
    private val lock = Any()
    private var owner: String? = null

    fun tryAcquire(candidate: String): Boolean = synchronized(lock) {
        if (owner != null) return false
        owner = candidate
        true
    }

    fun release(candidate: String) = synchronized(lock) {
        if (owner == candidate) owner = null
    }

    fun forceRelease() = synchronized(lock) {
        owner = null
    }

    fun holder(): String? = synchronized(lock) { owner }

    fun owns(candidate: String): Boolean = synchronized(lock) { owner == candidate }

    fun isBusy(): Boolean = synchronized(lock) { owner != null }
}

internal data class ApiTaskView(
    val id: String,
    val goal: String,
    val status: String,
    val steps: Int = 0,
    val reply: String = "",
    val blockedReason: String = "",
    val notes: List<String> = emptyList(),
    val noteProgress: String? = null,
    val pendingQuestion: String = "",
    val runtimeLogId: String? = null,
    val createdAtMs: Long,
    val finishedAtMs: Long? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("task_id", id)
        .put("goal", goal)
        .put("status", status)
        .put("steps", steps)
        .put("reply", reply)
        .put("blocked_reason", blockedReason)
        .put("notes", JSONArray(notes))
        .put("note_progress", noteProgress ?: JSONObject.NULL)
        .put("pending_question", pendingQuestion)
        .put("runtime_log_id", runtimeLogId ?: JSONObject.NULL)
        .put("created_at_ms", createdAtMs)
        .put("finished_at_ms", finishedAtMs ?: JSONObject.NULL)
}

/**
 * 路由、互斥与任务账本。认证、限流、请求大小与审计由传输层处理。
 * 只读查询与 stop 永不进入互斥闸门。
 */
internal class OpenApiController(
    private val runtime: OpenApiRuntime,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val idFactory: () -> String = { "api-" + UUID.randomUUID().toString() },
    private val auditLog: ApiAuditLog? = null,
) {
    private val gate = ApiExecutionGate()
    private val lock = Any()

    /** 设置更新与审计写入同一临界区：两条 PATCH 的提交序与审计序一致（t0158/t0198）。 */
    private val settingsAuditLock = Any()
    private val tasks = LinkedHashMap<String, ApiTaskView>()
    fun handle(request: ApiHttpRequest): ApiHttpResponse = try {
        route(request)
    } catch (error: ApiBadRequest) {
        ApiHttpResponse.error(400, error.message ?: "请求参数无效")
    } catch (error: org.json.JSONException) {
        ApiHttpResponse.error(400, "请求体不是合法 JSON")
    } catch (error: Exception) {
        ApiHttpResponse.error(500, "开放 API 内部错误：${error.message ?: error.javaClass.simpleName}")
    }

    private fun route(request: ApiHttpRequest): ApiHttpResponse {
        val segments = request.path.trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.firstOrNull() != "v1") return ApiHttpResponse.error(404, "未知接口路径")
        val v1 = segments.drop(1)
        if (v1.isNotEmpty()) {
            // `/v1/runtime-logs/clear` 不登记为清空入口（清空走 `DELETE /v1/runtime-logs`），
            // 避免把任务 id "clear" 误当合法任务详情。
            if (v1 == listOf("runtime-logs", "clear")) {
                return ApiHttpResponse.error(404, "未知接口路径")
            }
            // 路由表是端点存在性与方法许可的单一事实来源：未登记路径 404，方法不符 405，
            // 再进入下方 when 分发具体处理器；Skill 契约测试与 405 探针均从 ROUTE_SPECS 派生。
            val spec = ROUTE_SPECS
                .filter { matchesRouteTemplate(it.template, v1) }
                .minByOrNull { it.template.count { ch -> ch == '{' } }
                ?: return ApiHttpResponse.error(404, "未知接口路径")
            if (request.method !in spec.methods) return methodNotAllowed()
        }
        // 极简模式门禁只作用于已注册路由与合法方法：未知路径/不支持方法先回 404/405。
        if (runtime.minimalModeEnabled() && MinimalUnsupportedRoutes.matches(v1)) {
            return ApiHttpResponse.json(
                501,
                JSONObject()
                    .put("ok", false)
                    .put("error_code", "UNSUPPORTED_IN_MINIMAL_MODE")
                    .put("error", "极简模式下该接口不可用，请在设置中切换到全功能模式后重试。")
                    .put("edition", EDITION_STANDALONE),
            )
        }
        return when (v1) {
            emptyList<String>(), listOf("health") -> health()
            listOf("device") -> device(request)
            listOf("screenshot") -> screenshot(request)
            listOf("apps") -> apps(request)
            listOf("readiness") -> readOnly(request) {
                ApiHttpResponse.ok(runtime.readinessJson().put("minimal_mode", runtime.minimalModeEnabled()))
            }
            listOf("audit") -> audit(request)
            listOf("tasks") -> when (request.method) {
                "GET" -> listTasks()
                "POST" -> createTask(request.bodyJson())
                else -> methodNotAllowed()
            }
            listOf("tasks", "current") -> if (request.method == "GET") currentTask() else methodNotAllowed()
            listOf("tasks", "stop") -> if (request.method == "POST") stopAll() else methodNotAllowed()
            listOf("observation") -> observation(request)
            listOf("actions", "tap") -> atomic(request) { body ->
                AgentAction.Tap(coordinate(body, "x"), coordinate(body, "y"))
            }
            listOf("actions", "long_press") -> atomic(request) { body ->
                val duration = body.optInt("duration_ms", AgentAction.LongPress.DEFAULT_LONG_PRESS_MS)
                if (duration !in 100..5_000) throw ApiBadRequest("duration_ms 需在 100..5000")
                AgentAction.LongPress(coordinate(body, "x"), coordinate(body, "y"), duration)
            }
            listOf("actions", "swipe") -> atomic(request) { body -> swipeAction(body) }
            listOf("actions", "pinch") -> atomic(request) { body -> pinchAction(body) }
            listOf("actions", "double_tap") -> atomic(request) { body -> doubleTapAction(body) }
            listOf("actions", "drag") -> atomic(request) { body -> dragAction(body) }
            listOf("actions", "type") -> atomic(request) { body -> typeAction(body) }
            listOf("actions", "key") -> atomic(request) { body ->
                val combo = body.optString("combo", "").trim()
                if (combo.isEmpty()) throw ApiBadRequest("缺少 combo")
                AgentAction.Key(combo)
            }
            listOf("actions", "tap_element") -> tapElement(request)
            listOf("actions", "wait") -> waitAction(request)
            listOf("actions", "open_url") -> openUrl(request)
            listOf("actions", "launch") -> atomic(request) { body ->
                val pkg = body.optString("package", "").trim()
                if (pkg.isEmpty()) throw ApiBadRequest("缺少 package")
                AgentAction.Launch(pkg)
            }
            listOf("actions", "back") -> atomic(request) { AgentAction.Back }
            listOf("actions", "home") -> atomic(request) { AgentAction.Home }
            listOf("actions", "batch") -> batchAction(request)
            listOf("media") -> media(request)
            listOf("permissions") -> permissions(request)
            listOf("permissions", "request") -> permissionRequest(request)
            listOf("files") -> files(request)
            listOf("files", "list") -> filesList(request)
            listOf("files", "read") -> filesRead(request)
            listOf("contacts") -> contacts(request)
            listOf("sms") -> sms(request)
            listOf("notifications") -> notifications(request)
            listOf("camera", "capture") -> cameraCapture(request)
            listOf("location") -> location(request)
            listOf("dialer", "call") -> dialerCall(request)
            listOf("screen") -> readOnly(request) { ApiHttpResponse.ok(runtime.screenJson()) }
            listOf("screen", "keep_awake") -> keepAwake(request)
            listOf("screen", "wake") -> wake(request)
            listOf("peripheral") -> readOnly(request) { ApiHttpResponse.ok(runtime.peripheralJson()) }
            listOf("peripheral", "connect") -> writeAction(request) {
                runtime.connectPeripheral()
            }
            listOf("peripheral", "disconnect") -> writeAction(request) { runtime.disconnectPeripheral() }
            listOf("peripheral", "unpair") -> writeAction(request) { runtime.unpairPeripheral() }
            listOf("peripheral", "firmware-upgrade") -> firmwareUpgrade(request)
            listOf("wake-words") -> readOnly(request) {
                if (request.method == "GET") ApiHttpResponse.ok(runtime.wakeWordsJson()) else methodNotAllowed()
            }
            listOf("wake-words", "select") -> writeAction(request) {
                val word = bodyOrNull(request)?.optString("word_id", "").orEmpty()
                if (word.isEmpty()) throw ApiBadRequest("缺少 word_id")
                runtime.selectWakeWord(word)
            }
            listOf("speech") -> writeAction(request) {
                val text = bodyOrNull(request)?.optString("text", "").orEmpty().trim()
                if (text.isEmpty()) throw ApiBadRequest("缺少 text")
                if (text.length > MAX_TEXT_CHARS) throw ApiBadRequest("text 过长")
                runtime.speak(text)
            }
            listOf("voice", "listen") -> voiceListen(request)
            listOf("voice", "transcript") -> readOnly(request) {
                ApiHttpResponse.ok(runtime.voiceTranscript().toJson())
            }
            listOf("clipboard") -> clipboard(request)
            listOf("memory") -> memory(request)
            listOf("backup", "export") -> backupExport(request)
            listOf("backup", "import") -> backupImport(request)
            listOf("history") -> history(request)
            listOf("settings") -> settings(request)
            listOf("vlm-profiles") -> vlmProfiles(request)
            listOf("runtime-logs") -> when (request.method) {
                "DELETE" -> clearRuntimeLogs()
                else -> runtimeLogs(request, emptyList())
            }
            else -> when {
                v1.size == 2 && v1[0] == "media" -> mediaItem(request, v1[1])
                v1.size == 2 && v1[0] == "tasks" -> taskStatus(v1[1])
                v1.size == 3 && v1[0] == "tasks" && v1[2] == "reply" -> replyTask(request, v1[1])
                v1.size == 3 && v1[0] == "tasks" && v1[2] == "stop" ->
                    if (request.method == "POST") stopTask(v1[1]) else methodNotAllowed()
                v1.size == 3 && v1[0] == "vlm-profiles" -> vlmProfileItem(request, v1[1], v1[2])
                v1.size == 2 && v1[0] == "vlm-profiles" -> deleteVlmProfile(request, v1[1])
                v1.size >= 2 && v1[0] == "runtime-logs" -> runtimeLogs(request, v1.drop(1))
                else -> ApiHttpResponse.error(404, "未知接口路径")
            }
        }
    }

    private fun health(): ApiHttpResponse {
        val device = runtime.deviceJson()
        val peripheral = runtime.peripheralJson()
        return ApiHttpResponse.ok(
            JSONObject()
                .put("ok", true)
                .put("service", "obot-open-api")
                .put("version", "v1")
                .put("busy", gate.isBusy() || runtime.isExecutionBusy())
                .put("device_id", device.optString(DEVICE_ID))
                .put("device_name", device.optString(DEVICE_NAME))
                .put("edition", EDITION_STANDALONE)
                .put("minimal_mode", runtime.minimalModeEnabled())
                .put("peripheral_link", peripheral.optString("transport", LanDiscoveryTxt.LINK_NONE))
                .put("peripheral_connected", peripheral.optBoolean("connected", false))
                .put("peripheral_summary", peripheral.optString("link_summary"))
                .put("board_name", peripheral.optString("board_id", ""))
                .put("board_id", peripheral.optString("board_id", "")),
        )
    }

    private fun device(request: ApiHttpRequest): ApiHttpResponse {
        return when (request.method) {
            "GET" -> ApiHttpResponse.ok(
                JSONObject()
                    .put("ok", true)
                    .put("minimal_mode", runtime.minimalModeEnabled())
                    .put("device", devicePayload()),
            )
            "PATCH" -> {
                val body = request.bodyJson()
                if (body.has("device_group")) {
                    throw ApiBadRequest("未知字段：device_group")
                }
                if (!body.has("device_name")) {
                    throw ApiBadRequest("至少需要提供 device_name")
                }
                // 与 /v1/settings 的 risk_guard_enabled 同强度：字段出现时必须是 JSON 字符串。
                // JSON null/数字/对象/数组/布尔经 optString 会变成 "null"/"1"/"{...}" 文本，
                // 一旦落盘就成为 mDNS 实例名与 TXT，客户端误用不得污染持久身份。
                listOf(DEVICE_NAME).forEach { key ->
                    if (body.has(key) && body.opt(key) !is String) {
                        throw ApiBadRequest("$key 必须是字符串")
                    }
                }
                // 字段是否出现、缺省字段取何值都只在存储锁内判断：端点不读锁外旧快照，
                // 否则并发两个单字段 PATCH 会各自把对方的字段写回旧值。
                var rejection: String? = null
                runtime.saveDeviceIdentity { config ->
                    val name = body.optString("device_name")
                    DeviceIdentity.mutationError(name)?.let { error ->
                        rejection = error
                        return@saveDeviceIdentity null
                    }
                    config.withDeviceName(name.trim())
                } ?: return ApiHttpResponse.error(
                    if (rejection != null) 400 else 500,
                    rejection ?: "保存设备名称失败",
                )
                ApiHttpResponse.ok(
                    JSONObject()
                        .put("ok", true)
                        .put("minimal_mode", runtime.minimalModeEnabled())
                        .put("device", devicePayload()),
                )
            }
            else -> methodNotAllowed()
        }
    }

    private fun createTask(body: JSONObject): ApiHttpResponse {
        val goal = body.optString("goal", "").trim()
        if (goal.isEmpty()) throw ApiBadRequest("缺少 goal")
        if (goal.length > MAX_GOAL_CHARS) throw ApiBadRequest("goal 过长")
        if (gate.isBusy() || runtime.isExecutionBusy()) {
            return ApiHttpResponse.error(409, "已有任务或原子操作在执行，请稍后重试")
        }
        val id = idFactory()
        val view = ApiTaskView(
            id = id,
            goal = goal,
            status = "running",
            createdAtMs = clockMs(),
        )
        synchronized(lock) {
            tasks[id] = view
            while (tasks.size > MAX_TASKS) tasks.remove(tasks.keys.first())
        }
        val owner = "task:$id"
        if (!gate.tryAcquire(owner)) {
            synchronized(lock) { tasks.remove(id) }
            return ApiHttpResponse.error(409, "已有任务或原子操作在执行，请稍后重试")
        }
        val accepted = try {
            runtime.startTask(goal) { result -> finishTask(id, result) }
        } catch (error: Exception) {
            gate.release(owner)
            synchronized(lock) { tasks.remove(id) }
            throw error
        }
        if (!accepted) {
            gate.release(owner)
            synchronized(lock) { tasks.remove(id) }
            return ApiHttpResponse.error(409, "端侧拒绝执行：已有本地任务、无线升级或执行资源占用")
        }
        return ApiHttpResponse.json(202, JSONObject()
            .put("task_id", id)
            .put("status", "running")
            .put("poll", "/v1/tasks/$id"))
    }

    private fun finishTask(id: String, result: ApiTaskResult) {
        updateTask(id) { current ->
            if (current.status == "stopped") {
                current
            } else {
                current.copy(
                    status = result.status,
                    steps = result.steps,
                    reply = result.reply,
                    blockedReason = result.blockedReason,
                    notes = result.notes,
                    noteProgress = result.noteProgress,
                    pendingQuestion = if (result.status == "ask_user") result.reply else "",
                    runtimeLogId = result.runtimeLogId,
                    finishedAtMs = if (result.status == "ask_user") null else clockMs(),
                )
            }
        }
        gate.release("task:$id")
    }

    private fun replyTask(request: ApiHttpRequest, id: String): ApiHttpResponse {
        if (request.method != "POST") return methodNotAllowed()
        val answer = request.bodyJson().optString("answer", "").trim()
        if (answer.isEmpty()) throw ApiBadRequest("缺少 answer")
        if (answer.length > MAX_GOAL_CHARS) throw ApiBadRequest("answer 过长")
        val current = findTask(id) ?: return ApiHttpResponse.error(404, "任务不存在")
        if (current.status != "ask_user") return ApiHttpResponse.error(409, "任务当前不在追问态")
        if (gate.isBusy() || runtime.isExecutionBusy()) return ApiHttpResponse.error(409, "已有任务或原子操作在执行，请稍后重试")
        val owner = "task:$id"
        if (!gate.tryAcquire(owner)) return ApiHttpResponse.error(409, "已有任务或原子操作在执行，请稍后重试")
        val accepted = try {
            runtime.submitFollowUp(answer) { result -> finishTask(id, result) }
        } catch (error: Exception) {
            gate.release(owner)
            throw error
        }
        if (!accepted) {
            gate.release(owner)
            // 仅不可逆确认过期时任务终态化（t0112 f0012）：忙碌等拒绝保留 ask_user 可重试。
            if (runtime.wasIrreversibleConfirmationExpired()) {
                updateTask(id) {
                    if (it.status == "ask_user") {
                        it.copy(
                            status = "blocked_decision",
                            pendingQuestion = "",
                            blockedReason = "不可逆操作确认已过期",
                            finishedAtMs = clockMs(),
                        )
                    } else {
                        it
                    }
                }
            }
            return ApiHttpResponse.error(409, "端侧拒绝续跑：追问已失效或执行资源占用")
        }
        updateTask(id) {
            if (it.status.isTerminal()) it else it.copy(status = "running", pendingQuestion = "", finishedAtMs = null)
        }
        return ApiHttpResponse.json(202, JSONObject().put("task_id", id).put("status", "running"))
    }

    private fun taskStatus(id: String): ApiHttpResponse {
        val task = findTask(id) ?: return ApiHttpResponse.error(404, "任务不存在")
        return ApiHttpResponse.ok(task.toJson())
    }

    private fun currentTask(): ApiHttpResponse {
        val task = synchronized(lock) { tasks.values.lastOrNull() }
            ?: return ApiHttpResponse.ok(JSONObject().put("ok", true).put("task", JSONObject.NULL))
        return ApiHttpResponse.ok(task.toJson())
    }

    private fun listTasks(): ApiHttpResponse {
        val list = synchronized(lock) { tasks.values.toList() }
        return ApiHttpResponse.ok(
            JSONObject()
                .put("ok", true)
                .put("tasks", JSONArray().apply { list.forEach { put(it.toJson()) } }),
        )
    }

    private fun stopAll(): ApiHttpResponse {
        val elapsed = runtime.stopAll()
        gate.forceRelease()
        synchronized(lock) {
            tasks.replaceAll { _, task ->
                if (task.status == "running" || task.status == "ask_user") {
                    task.copy(status = "stopped", finishedAtMs = clockMs(), pendingQuestion = "")
                } else {
                    task
                }
            }
        }
        return ApiHttpResponse.ok(JSONObject().put("stopped", true).put("elapsed_ms", elapsed))
    }

    private fun stopTask(id: String): ApiHttpResponse {
        val task = findTask(id) ?: return ApiHttpResponse.error(404, "任务不存在")
        if (task.status.isTerminal()) return ApiHttpResponse.ok(JSONObject().put("stopped", false).put("status", task.status))
        return stopAll()
    }

    private fun observation(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "GET") return methodNotAllowed()
        val includeScreenshot = request.query["include_screenshot"]?.lowercase() in setOf("1", "true", "yes")
        val body = runtime.observation(includeScreenshot)
        if (!body.optBoolean("ok", false)) {
            return ApiHttpResponse.json(body.optInt("status", 500), body)
        }
        return ApiHttpResponse.ok(body)
    }

    private fun atomic(request: ApiHttpRequest, build: (JSONObject) -> AgentAction): ApiHttpResponse {
        if (request.method != "POST") return methodNotAllowed()
        val action = build(request.bodyJson())
        return withAtomicGate {
            toActionResponse(action, runtime.execute(action))
        }
    }

    private val atomicOwnerSeq = AtomicLong(0)

    private fun withAtomicGate(block: (String) -> ApiHttpResponse): ApiHttpResponse {
        // 每次原子执行唯一持有者：急停 forceRelease 后新动作占槽，旧动作延迟退出时
        // release(旧 owner) 不得误释放新动作的执行槽（t0229）。
        val owner = "atomic-${atomicOwnerSeq.incrementAndGet()}"
        // tryAcquire 失败表示已有他人持有门闩，绝不能替对方释放。
        if (!gate.tryAcquire(owner)) {
            return typedError(409, "BUSY", "已有任务或原子操作在执行，请先等待或停止")
        }
        if (runtime.isExecutionBusy()) {
            gate.release(owner)
            return typedError(409, "BUSY", "已有任务或原子操作在执行，请先等待或停止")
        }
        return try {
            block(owner)
        } catch (error: ApiBadRequest) {
            throw error
        } catch (error: Exception) {
            ApiHttpResponse.error(500, "原子操作执行异常：${error.message ?: error.javaClass.simpleName}")
        } finally {
            gate.release(owner)
        }
    }

    private fun toActionResponse(action: AgentAction, result: ExecutionResult): ApiHttpResponse {
        val json = JSONObject()
            .put("ok", result.ok)
            .put("action", actionType(action))
            .put("detail", result.reason)
            .put("text_committed", result.textCommitted)
        result.error?.let { json.put("error_code", it.code.name) }
        if (result.foregroundPackage.isNotBlank()) json.put("foreground_package", result.foregroundPackage)
        result.textReceipt?.let { receipt ->
            json.put("route", receipt.route.name)
                .put("verified", receipt.verified)
                .put("masked_unverified", receipt.maskedUnverified)
                .put("submitted", receipt.submitted)
                .put("diagnostic", receipt.formatHonestSummary(""))
        }
        return if (result.ok) {
            ApiHttpResponse.ok(json)
        } else {
            // 状态码由类型化错误码决定，不再匹配 reason 中文文案：文案调整不会把 403/409 降级为 400。
            val status = when (result.error?.code) {
                com.obot.app.agent.ActionErrorCode.BUSY,
                com.obot.app.agent.ActionErrorCode.STALE_TARGET,
                com.obot.app.agent.ActionErrorCode.ACTION_UNSUPPORTED -> 409
                com.obot.app.agent.ActionErrorCode.RISK_BLOCKED,
                com.obot.app.agent.ActionErrorCode.PASSWORD_FIELD_RESTRICTED,
                -> 403
                else -> 400
            }
            ApiHttpResponse.json(status, json)
        }
    }

    private fun swipeAction(body: JSONObject): AgentAction {
        val hasCoordinates = body.has("x1") && body.has("y1") && body.has("x2") && body.has("y2")
        if (hasCoordinates) {
            val duration = body.optInt("duration_ms", 350)
            if (duration !in 100..5_000) throw ApiBadRequest("duration_ms 需在 100..5000")
            return AgentAction.Swipe(
                coordinate(body, "x1"),
                coordinate(body, "y1"),
                coordinate(body, "x2"),
                coordinate(body, "y2"),
                duration,
            )
        }
        val direction = SwipeDirection.fromWire(body.optString("direction", "up"))
            ?: throw ApiBadRequest("direction 仅支持 up/down/left/right")
        val magnitude = SwipeMagnitude.fromWire(body.optString("magnitude", "short"))
            ?: throw ApiBadRequest("magnitude 仅支持 short/long")
        val trajectory = SemanticSwipePlanner.plan(direction, magnitude)
        val duration = body.optInt("duration_ms", 350)
        if (duration !in 100..5_000) throw ApiBadRequest("duration_ms 需在 100..5000")
        return AgentAction.Swipe(
            trajectory.x1,
            trajectory.y1,
            trajectory.x2,
            trajectory.y2,
            duration,
        )
    }

    private fun pinchAction(body: JSONObject): AgentAction {
        val direction = body.optString("direction", "").trim().lowercase()
        if (direction !in setOf("in", "out")) throw ApiBadRequest("direction 仅支持 in|out")
        val magnitude = body.optString("magnitude", AgentAction.Pinch.MAGNITUDE_SHORT).trim().lowercase()
        if (magnitude !in setOf(AgentAction.Pinch.MAGNITUDE_SHORT, AgentAction.Pinch.MAGNITUDE_LONG)) {
            throw ApiBadRequest("magnitude 仅支持 short|long")
        }
        return AgentAction.Pinch(
            x = coordinate(body, "x"),
            y = coordinate(body, "y"),
            directionIn = direction == "in",
            magnitude = magnitude,
        )
    }

    private fun doubleTapAction(body: JSONObject): AgentAction {
        val interval = body.optInt("interval_ms", AgentAction.DoubleTap.DEFAULT_INTERVAL_MS)
        if (interval !in 40..1_000) throw ApiBadRequest("interval_ms 需在 40..1000")
        return AgentAction.DoubleTap(coordinate(body, "x"), coordinate(body, "y"), interval)
    }

    private fun dragAction(body: JSONObject): AgentAction {
        val hold = body.optInt("hold_ms", AgentAction.Drag.DEFAULT_HOLD_MS)
        if (hold !in 0..5_000) throw ApiBadRequest("hold_ms 需在 0..5000")
        val duration = body.optInt("duration_ms", AgentAction.Drag.DEFAULT_DURATION_MS)
        if (duration !in 100..5_000) throw ApiBadRequest("duration_ms 需在 100..5000")
        return AgentAction.Drag(
            coordinate(body, "x1"),
            coordinate(body, "y1"),
            coordinate(body, "x2"),
            coordinate(body, "y2"),
            hold,
            duration,
        )
    }

    private fun typeAction(body: JSONObject): AgentAction {
        val text = body.optString("text", "")
        if (text.length > MAX_TEXT_CHARS) throw ApiBadRequest("text 过长")
        if (text.contains('\n') || text.contains('\r')) throw ApiBadRequest("text 不支持换行符")
        val action = AgentAction.Type(
            text = text,
            clearFirst = body.optBoolean("clear_first", false),
            submit = body.optBoolean("submit", false),
        )
        if (body.has("x") && body.has("y")) {
            return action.withResolvedPoint(coordinate(body, "x"), coordinate(body, "y"))
        }
        return action
    }

    private fun history(request: ApiHttpRequest): ApiHttpResponse = when (request.method) {
        "GET" -> ApiHttpResponse.ok(JSONObject().put("ok", true).put("tasks", runtime.historyJson()))
        "DELETE" -> {
            runtime.clearHistory()
            ApiHttpResponse.ok()
        }
        else -> methodNotAllowed()
    }

    private fun settings(request: ApiHttpRequest): ApiHttpResponse {
        return when (request.method) {
            "GET" -> ApiHttpResponse.ok(
                JSONObject()
                    .put("ok", true)
                    .put("minimal_mode", runtime.minimalModeEnabled())
                    .put("settings", settingsJson()),
            )
            "PATCH", "POST" -> patchSettings(request)
            else -> methodNotAllowed()
        }
    }

    private fun devicePayload(): JSONObject =
        runtime.deviceJson().put("minimal_mode", runtime.minimalModeEnabled())

    private fun settingsJson(): JSONObject = configJson(runtime.currentConfig())
        .put("minimal_mode", runtime.minimalModeEnabled())
        .put("pointer_policy", runtime.pointerPolicy())
        .put("theme_mode", runtime.themeMode())

    private fun patchSettings(request: ApiHttpRequest): ApiHttpResponse {
        val body = request.bodyJson()
        val pointerPolicy = body.optionalString("pointer_policy")?.let { value ->
            if (value !in ApiSettingsValues.POINTER_POLICIES) {
                throw ApiBadRequest("pointer_policy 仅支持 auto/ble_abs/ble_rel")
            }
            value
        }
        val themeMode = body.optionalString("theme_mode")?.let { value ->
            if (value !in ApiSettingsValues.THEME_MODES) {
                throw ApiBadRequest("theme_mode 仅支持 system/light/dark")
            }
            value
        }
        val voiceSourceMode = body.optionalString("voice_source_mode")?.let { raw ->
            val parsed = runCatching { com.obot.app.agent.VoiceSourceMode.valueOf(raw.uppercase()) }.getOrNull()
                ?: throw ApiBadRequest("voice_source_mode 仅支持 AUTO/PERIPHERAL/PHONE")
            parsed
        }
        val requestedPort = if (body.has("api_port")) {
            when (val raw = body.opt("api_port")) {
                is Int -> raw
                else -> throw ApiBadRequest("api_port 必须是整数")
            }
        } else null
        // 配置读-改-写在存储锁内完成：端点只表达字段增量，避免锁外快照整份写回回滚并发写入。
        // 更新与审计补记在 settingsAuditLock 内串行，保证提交序与审计序一致（t0158/t0198）。
        var rejection: String? = null
        var portUnavailable = false
        var reservedSocket: java.net.ServerSocket? = null
        lateinit var previous: AgentConfig
        lateinit var updated: AgentConfig
        var afterSend: (() -> Unit)? = null
        synchronized(settingsAuditLock) {
            val updatedOrNull = runtime.updateConfig { config ->
                previous = config
                val riskGuard = when {
                    !body.has("risk_guard_enabled") -> config.riskGuardEnabled
                    body.opt("risk_guard_enabled") !is Boolean -> {
                        rejection = "risk_guard_enabled 必须是布尔值"
                        return@updateConfig null
                    }
                    else -> body.optBoolean("risk_guard_enabled")
                }
                val apiEnabled = when {
                    !body.has("api_enabled") -> config.apiEnabled
                    body.opt("api_enabled") !is Boolean -> {
                        rejection = "api_enabled 必须是布尔值"
                        return@updateConfig null
                    }
                    else -> body.optBoolean("api_enabled")
                }
                val candidate = config.copy(
                    scopeMode = body.optString("scope_mode").takeIf { it.isNotBlank() }?.let {
                        runCatching { com.obot.app.agent.AgentScopeMode.valueOf(it.uppercase()) }.getOrNull()
                            ?: run {
                                rejection = "scope_mode 仅支持 DAILY/DEV_TEST"
                                return@updateConfig null
                            }
                    } ?: config.scopeMode,
                    announceSteps = body.optBoolean("announce_steps", config.announceSteps),
                    executionLimitMode = body.optString("execution_limit_mode").takeIf { it.isNotBlank() }?.let {
                        runCatching { ExecutionLimitMode.valueOf(it.uppercase()) }.getOrNull()
                            ?: run {
                                rejection = "execution_limit_mode 仅支持 STEPS/TIME/BOTH"
                                return@updateConfig null
                            }
                    } ?: config.executionLimitMode,
                    maxSteps = body.optInt("max_steps", config.maxSteps),
                    maxDurationSec = body.optInt("max_duration_sec", config.maxDurationSec),
                    stuckThreshold = body.optInt("stuck_threshold", config.stuckThreshold),
                    captureMaxShortSide = body.optInt("capture_short_side", config.captureMaxShortSide),
                    maxHistory = body.optInt("max_history", config.maxHistory),
                    historyMaxAgeDays = body.optInt("history_max_age_days", config.historyMaxAgeDays),
                    runtimeLogQuotaMb = body.optInt("runtime_log_quota_mb", config.runtimeLogQuotaMb),
                    apiPort = requestedPort ?: config.apiPort,
                    riskGuardEnabled = riskGuard,
                    apiEnabled = apiEnabled,
                    voiceSourceMode = voiceSourceMode ?: config.voiceSourceMode,
                    pointerPolicy = pointerPolicy?.let { com.obot.app.executor.BlePointerPolicy.fromStorage(it) }
                        ?: config.pointerPolicy,
                    themeMode = themeMode?.let { com.obot.app.ui.ThemeMode.fromStorage(it) }
                        ?: config.themeMode,
                )
                candidate.settingsValidationError()?.let { error ->
                    rejection = error
                    return@updateConfig null
                }
                if (candidate.apiEnabled && (!config.apiEnabled || candidate.apiPort != config.apiPort)) {
                    try {
                        reservedSocket = OpenApiHttpServer.reservePort(candidate.apiPort)
                    } catch (_: java.io.IOException) {
                        portUnavailable = true
                        return@updateConfig null
                    }
                }
                candidate
            }
            if (updatedOrNull == null) {
                reservedSocket?.close()
                if (portUnavailable) return typedError(409, "API_PORT_UNAVAILABLE", "目标端口不可用")
                return ApiHttpResponse.error(if (rejection != null) 400 else 500, rejection ?: "保存设置失败")
            }
            updated = updatedOrNull
            afterSend = if (updated.apiEnabled != previous.apiEnabled || updated.apiPort != previous.apiPort) {
                { runtime.syncApiListener(updated, reservedSocket) }
            } else null

            val source = "api:${request.remoteAddress}"
            val httpMethod = request.method.uppercase()
            // pointer/theme 已并入同一配置更新（t0198）：旧值由 transform 锁内快照 previous 提供，
            // 审计在提交成功后按 pointer_policy、theme_mode、其余字段次序补记（次序同 t0158）。
            listOf(
                Triple(
                    "pointer_policy",
                    previous.pointerPolicy.storageValue,
                    updated.pointerPolicy.storageValue,
                ),
                Triple("theme_mode", previous.themeMode.storageValue, updated.themeMode.storageValue),
                Triple("risk_guard_enabled", previous.riskGuardEnabled.toString(), updated.riskGuardEnabled.toString()),
                Triple("scope_mode", previous.scopeMode.name, updated.scopeMode.name),
                Triple("api_port", previous.apiPort.toString(), updated.apiPort.toString()),
                Triple("api_enabled", previous.apiEnabled.toString(), updated.apiEnabled.toString()),
                Triple("voice_source_mode", previous.voiceSourceMode.name, updated.voiceSourceMode.name),
                Triple("announce_steps", previous.announceSteps.toString(), updated.announceSteps.toString()),
                Triple(
                    "execution_limit_mode",
                    previous.executionLimitMode.name,
                    updated.executionLimitMode.name,
                ),
                Triple("max_steps", previous.maxSteps.toString(), updated.maxSteps.toString()),
                Triple("max_duration_sec", previous.maxDurationSec.toString(), updated.maxDurationSec.toString()),
                Triple("stuck_threshold", previous.stuckThreshold.toString(), updated.stuckThreshold.toString()),
                Triple(
                    "capture_short_side",
                    previous.captureMaxShortSide.toString(),
                    updated.captureMaxShortSide.toString(),
                ),
                Triple("max_history", previous.maxHistory.toString(), updated.maxHistory.toString()),
                Triple(
                    "history_max_age_days",
                    previous.historyMaxAgeDays.toString(),
                    updated.historyMaxAgeDays.toString(),
                ),
                Triple(
                    "runtime_log_quota_mb",
                    previous.runtimeLogQuotaMb.toString(),
                    updated.runtimeLogQuotaMb.toString(),
                ),
            ).forEach { (field, oldValue, newValue) ->
                if (oldValue != newValue) {
                    auditLog?.appendSettingChange(field, oldValue, newValue, source, httpMethod)
                }
            }
            if (previous.themeMode != updated.themeMode) {
                runtime.applyThemeMode()
            }
        }

        if (updated.voiceSourceMode != previous.voiceSourceMode) {
            runtime.applyVoiceSourceMode()
        }

        val bodyAfterUpdate = configJson(updated)
            .put("minimal_mode", runtime.minimalModeEnabled())
            .put("pointer_policy", runtime.pointerPolicy())
            .put("theme_mode", runtime.themeMode())
        return ApiHttpResponse.ok(
            JSONObject()
                .put("ok", true)
                .put("minimal_mode", runtime.minimalModeEnabled())
                .put("settings", bodyAfterUpdate),
        ).copy(afterSend = afterSend)
    }

    private fun JSONObject.optionalString(key: String): String? {
        if (!has(key)) return null
        val raw = opt(key)
        if (raw !is String) throw ApiBadRequest("$key 必须是字符串")
        return raw
    }

    private fun vlmProfiles(request: ApiHttpRequest): ApiHttpResponse {
        return when (request.method) {
            "GET" -> ApiHttpResponse.ok(
                JSONObject()
                    .put("ok", true)
                    .put("active_profile_id", runtime.currentConfig().activeVlmProfileId ?: JSONObject.NULL)
                    .put("profiles", JSONArray().apply { runtime.currentConfig().vlmProfiles.forEach { put(profileJson(it)) } }),
            )
            "POST" -> {
                val profile = profileFromJson(request.bodyJson())
                profile.validationError()?.let { return ApiHttpResponse.error(400, it) }
                val config = runtime.currentConfig().upsertVlmProfile(profile)
                if (!runtime.saveConfig(config)) return ApiHttpResponse.error(500, "保存模型配置失败")
                ApiHttpResponse.ok(JSONObject().put("ok", true).put("profile", profileJson(profile)))
            }
            else -> methodNotAllowed()
        }
    }

    private fun vlmProfileItem(request: ApiHttpRequest, id: String, action: String): ApiHttpResponse {
        return when (action) {
            "activate" -> {
                if (request.method != "POST") return methodNotAllowed()
                val config = runtime.currentConfig()
                if (config.vlmProfiles.none { it.id == id }) return ApiHttpResponse.error(404, "模型配置不存在")
                if (!runtime.saveConfig(config.activateVlmProfile(id))) return ApiHttpResponse.error(500, "切换模型失败")
                ApiHttpResponse.ok(JSONObject().put("ok", true).put("active_profile_id", id))
            }
            "probe" -> {
                if (request.method != "POST") return methodNotAllowed()
                val profile = runtime.currentConfig().vlmProfiles.firstOrNull { it.id == id }
                    ?: return ApiHttpResponse.error(404, "模型配置不存在")
                val outcome = runtime.probeVlm(profile)
                ApiHttpResponse.ok(
                    JSONObject()
                        .put("ok", true)
                        .put("passed", outcome.passed)
                        .put("status", outcome.status.name)
                        .put("message", outcome.message),
                )
            }
            else -> ApiHttpResponse.error(404, "未知模型操作")
        }
    }

    private fun deleteVlmProfile(request: ApiHttpRequest, id: String): ApiHttpResponse {
        if (request.method != "DELETE") return methodNotAllowed()
        val config = runtime.currentConfig()
        if (config.vlmProfiles.none { it.id == id }) return ApiHttpResponse.error(404, "模型配置不存在")
        if (!runtime.saveConfig(config.removeVlmProfile(id))) return ApiHttpResponse.error(500, "删除模型失败")
        return ApiHttpResponse.ok(JSONObject().put("ok", true).put("active_profile_id", runtime.currentConfig().activeVlmProfileId ?: JSONObject.NULL))
    }

    private fun runtimeLogs(request: ApiHttpRequest, rest: List<String>): ApiHttpResponse {
        if (request.method != "GET") return methodNotAllowed()
        val reader = runtime.runtimeLogReader()
        return when {
            rest.isEmpty() -> {
                val list = reader.listTasks()
                val usage = reader.usage()
                ApiHttpResponse.ok(
                    JSONObject()
                        .put("ok", true)
                        .put("used_bytes", usage.usedBytes)
                        .put("quota_bytes", usage.quotaBytes)
                        .put("tasks", JSONArray().apply { list.forEach { put(logSummaryJson(it)) } }),
                )
            }
            rest.size == 1 -> {
                val task = reader.readTaskMeta(rest[0]) ?: return ApiHttpResponse.error(404, "运行日志任务不存在")
                ApiHttpResponse.ok(
                    JSONObject()
                        .put("ok", true)
                        .put("task", logSummaryJson(task.summary))
                        .put("steps_jsonl", task.stepsJsonl)
                        .put("screenshot_steps", JSONArray(task.screenshotSteps)),
                )
            }
            rest.size == 3 && rest[1] == "screenshots" -> {
                val step = rest[2].toIntOrNull() ?: return ApiHttpResponse.error(400, "步骤号无效")
                val bytes = reader.readScreenshot(rest[0], step)
                    ?: return ApiHttpResponse.error(404, "步骤截图不存在")
                ApiHttpResponse.jpeg(bytes)
            }
            else -> ApiHttpResponse.error(404, "未知运行日志路径")
        }
    }

    private fun screenshot(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "GET") return methodNotAllowed()
        val config = runtime.currentConfig()
        val maxShortSide = ApiQuery.int(
            request.query, "max_short_side", config.captureMaxShortSide,
            ApiLimits.MIN_MAX_SHORT_SIDE..ApiLimits.MAX_MAX_SHORT_SIDE,
        ) { throw ApiBadRequest(it) }
        val quality = ApiQuery.int(
            request.query, "quality", ApiLimits.DEFAULT_JPEG_QUALITY,
            ApiLimits.MIN_JPEG_QUALITY..ApiLimits.MAX_JPEG_QUALITY,
        ) { throw ApiBadRequest(it) }
        return when (val shot = runtime.captureScreenshot(maxShortSide, quality)) {
            is ApiScreenshot.Jpeg -> ApiHttpResponse.jpeg(shot.bytes)
            ApiScreenshot.Locked -> typedError(403, "SCREENSHOT_LOCKED", "手机已锁定，请解锁后重试")
            ApiScreenshot.SecureFrame -> if (config.riskGuardEnabled) {
                typedError(403, "SCREENSHOT_SECURE_BLOCKED", "受保护窗口禁止截图")
            } else {
                typedError(503, "SCREENSHOT_FAILED", "受保护窗口禁止截图")
            }
            is ApiScreenshot.Failed -> typedError(503, "SCREENSHOT_FAILED", "截图失败：${shot.reason}")
        }
    }

    private fun apps(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "GET") return methodNotAllowed()
        val query = request.query["query"].orEmpty().trim()
        if (query.length > ApiLimits.MAX_QUERY_CHARS) throw ApiBadRequest("query 过长")
        val apps = runtime.installedApps(query)
        return ApiHttpResponse.ok(
            JSONObject()
                .put("ok", true)
                .put("query", query)
                .put("count", apps.size)
                .put("apps", JSONArray().apply {
                    apps.forEach { (pkg, label) ->
                        put(JSONObject().put("name", label).put("package", pkg))
                    }
                }),
        )
    }

    private fun audit(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "GET") return methodNotAllowed()
        val limit = ApiQuery.int(
            request.query, "limit", ApiLimits.DEFAULT_AUDIT_LIMIT,
            ApiLimits.MIN_AUDIT_LIMIT..ApiLimits.MAX_AUDIT_LIMIT,
        ) { throw ApiBadRequest(it) }
        return ApiHttpResponse.ok(JSONObject().put("ok", true).put("entries", runtime.auditEntries(limit)))
    }

    private fun tapElement(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "POST") return methodNotAllowed()
        val body = request.bodyJson()
        val target = body.optString("target", "").trim()
        if (target.isEmpty()) throw ApiBadRequest("缺少 target")
        if (target.length > ApiLimits.MAX_TARGET_CHARS) throw ApiBadRequest("target 过长")
        val signature = body.opt("signature").let { raw ->
            if (raw == null || raw == JSONObject.NULL) return@let null
            if (raw !is String) throw ApiBadRequest("signature 必须是字符串")
            raw.trim().takeIf { it.isNotEmpty() }
        }
        if ((signature?.length ?: 0) > ApiLimits.MAX_SIGNATURE_CHARS) throw ApiBadRequest("signature 过长")
        return withAtomicGate {
            when (val resolution = runtime.resolveElement(target, signature)) {
                is ApiElementResolution.Resolved -> {
                    val response = toActionResponse(resolution.action, runtime.executeElement(resolution))
                    response.json
                        ?.put("target", target)
                        ?.put("ref", resolution.ref ?: JSONObject.NULL)
                        ?.put("label", resolution.label ?: JSONObject.NULL)
                        ?.put("matched_by", resolution.matchedBy)
                    response
                }
                is ApiElementResolution.Ambiguous -> typedError(
                    400,
                    "TARGET_AMBIGUOUS",
                    "当前画面有多个匹配「${resolution.target}」的控件，请用 @编号 指定",
                    JSONObject().put("candidates", JSONArray(resolution.candidates)),
                )
                is ApiElementResolution.NotFound -> typedError(
                    400,
                    "TARGET_NOT_FOUND",
                    resolution.hint,
                    JSONObject().put("candidates", JSONArray(resolution.candidates)),
                )
                is ApiElementResolution.Stale -> typedError(
                    409,
                    "STALE_TARGET",
                    "页面内容已变化，旧 @编号 已不可信，请重新观测后再点击",
                )
            }
        }
    }

    private fun waitAction(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "POST") return methodNotAllowed()
        val body = request.bodyJson()
        if (!body.has("ms")) throw ApiBadRequest("缺少 ms")
        val ms = body.optInt("ms", Int.MIN_VALUE)
        if (ms !in ApiLimits.MIN_WAIT_MS..ApiLimits.MAX_WAIT_MS) {
            throw ApiBadRequest("ms 需在 ${ApiLimits.MIN_WAIT_MS}..${ApiLimits.MAX_WAIT_MS}")
        }
        val action = AgentAction.Wait(ms)
        return withAtomicGate {
            toActionResponse(action, runtime.execute(action))
        }
    }

    private fun openUrl(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "POST") return methodNotAllowed()
        val body = request.bodyJson()
        val uri = body.optString("uri", "").trim()
        if (uri.isEmpty()) throw ApiBadRequest("缺少 uri")
        if (uri.length > ApiLimits.MAX_URI_CHARS) throw ApiBadRequest("uri 过长")
        return withAtomicGate {
            val result = runtime.openUrl(uri)
            when {
                !result.allowed -> typedError(403, "URL_NOT_ALLOWED", result.reason.ifBlank { "深链不在当前作用域允许范围" })
                result.errorCode == com.obot.app.agent.ActionErrorCode.BUSY -> typedError(409, "BUSY", result.reason)
                result.errorCode == com.obot.app.agent.ActionErrorCode.RISK_BLOCKED -> typedError(403, "RISK_BLOCKED", result.reason)
                !result.ok -> typedError(400, "OPEN_URL_FAILED", result.reason.ifBlank { "无法打开深链" })
                else -> ApiHttpResponse.ok(
                    JSONObject()
                        .put("ok", true)
                        .put("uri", uri)
                        .put("foreground_package", result.foregroundPackage),
                )
            }
        }
    }

    /** 微批：整批共享一次原子门闩，步间短路语义见 task AC-0001（t0151）。 */
    private fun batchAction(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "POST") return methodNotAllowed()
        val body = request.bodyJson()
        val steps = body.optJSONArray("steps") ?: throw ApiBadRequest("缺少 steps 数组")
        if (steps.length() !in 1..10) throw ApiBadRequest("steps 需为 1..10 步")
        val expectPackage = body.optString("expect_package", "").trim().takeIf { it.isNotEmpty() }
        val includeObservation = if (body.has("include_observation")) body.optBoolean("include_observation") else true
        val includeScreenshot = body.optBoolean("include_screenshot", false)
        return withAtomicGate { gateOwner ->
            val receipts = JSONArray()
            var stoppedAt: Int? = null
            var stopError: String? = null
            var completed = 0
            for (index in 0 until steps.length()) {
                // 急停会释放执行门闩并允许新动作占槽：旧批次在下一步前发现门闩已易主即停，
                // 不得在停态被新动作重置后继续下发后续步骤（t0229）。
                if (!gate.owns(gateOwner)) {
                    stoppedAt = index
                    stopError = "STOPPED"
                    break
                }
                val step = steps.optJSONObject(index)
                if (step == null) {
                    receipts.put(batchReceipt(index, "", false, "步骤不是对象", "INVALID_STEP"))
                    stoppedAt = index
                    stopError = "INVALID_STEP"
                    break
                }
                val kind = step.optString("action", "").trim().lowercase()
                val outcome: BatchStepOutcome = try {
                    executeBatchStep(kind, step, resetStop = index == 0)
                } catch (error: ApiBadRequest) {
                    BatchStepOutcome(false, error.message ?: "参数不合法", "BAD_REQUEST")
                }
                val receipt = batchReceipt(index, kind, outcome.ok, outcome.detail, outcome.errorCode)
                if (outcome.foregroundPackage.isNotBlank()) {
                    receipt.put("foreground_package", outcome.foregroundPackage)
                }
                receipts.put(receipt)
                if (!outcome.ok) {
                    stoppedAt = index
                    stopError = outcome.errorCode ?: "STEP_FAILED"
                    break
                }
                completed++
                if (expectPackage != null) {
                    val foreground = runtime.observation(false).optString("foreground_package", "")
                    if (foreground != expectPackage) {
                        receipt.put("expect_package_matched", false)
                        stoppedAt = index
                        stopError = "EXPECT_PACKAGE_MISMATCH"
                        break
                    }
                    receipt.put("expect_package_matched", true)
                }
            }
            val response = JSONObject()
                .put("ok", stoppedAt == null)
                .put("action", "batch")
                .put("completed_steps", completed)
                .put("steps", receipts)
                .put("stopped_at_index", stoppedAt ?: JSONObject.NULL)
            stopError?.let { response.put("error_code", it) }
            if (includeObservation) {
                response.put("observation", runtime.observation(includeScreenshot))
            }
            ApiHttpResponse.ok(response)
        }
    }

    private data class BatchStepOutcome(
        val ok: Boolean,
        val detail: String,
        val errorCode: String?,
        val foregroundPackage: String = "",
    )

    private fun batchReceipt(index: Int, kind: String, ok: Boolean, detail: String, errorCode: String?): JSONObject {
        val receipt = JSONObject()
            .put("index", index)
            .put("action", kind)
            .put("ok", ok)
            .put("detail", detail)
        errorCode?.let { receipt.put("error_code", it) }
        return receipt
    }

    private fun executeBatchStep(
        kind: String,
        step: JSONObject,
        resetStop: Boolean,
    ): BatchStepOutcome {
        fun fromResult(result: com.obot.app.agent.ExecutionResult): BatchStepOutcome =
            BatchStepOutcome(
                ok = result.ok,
                detail = result.reason,
                errorCode = result.error?.code?.name,
                foregroundPackage = result.foregroundPackage,
            )
        fun run(action: AgentAction) = fromResult(runtime.executeBatchStep(action, resetStop))
        return when (kind) {
            "tap" -> run(AgentAction.Tap(coordinate(step, "x"), coordinate(step, "y")))
            "long_press" -> {
                val duration = step.optInt("duration_ms", AgentAction.LongPress.DEFAULT_LONG_PRESS_MS)
                if (duration !in 100..5_000) throw ApiBadRequest("duration_ms 需在 100..5000")
                run(AgentAction.LongPress(coordinate(step, "x"), coordinate(step, "y"), duration))
            }
            "swipe" -> run(swipeAction(step))
            "pinch" -> run(pinchAction(step))
            "double_tap" -> run(doubleTapAction(step))
            "drag" -> run(dragAction(step))
            "type" -> run(typeAction(step))
            "key" -> {
                val combo = step.optString("combo", "").trim()
                if (combo.isEmpty()) throw ApiBadRequest("缺少 combo")
                run(AgentAction.Key(combo))
            }
            "launch" -> {
                val pkg = step.optString("package", "").trim()
                if (pkg.isEmpty()) throw ApiBadRequest("缺少 package")
                run(AgentAction.Launch(pkg))
            }
            "wait" -> {
                if (!step.has("ms")) throw ApiBadRequest("缺少 ms")
                val ms = step.optInt("ms", Int.MIN_VALUE)
                if (ms !in ApiLimits.MIN_WAIT_MS..ApiLimits.MAX_WAIT_MS) {
                    throw ApiBadRequest("ms 需在 ${ApiLimits.MIN_WAIT_MS}..${ApiLimits.MAX_WAIT_MS}")
                }
                run(AgentAction.Wait(ms))
            }
            "back" -> run(AgentAction.Back)
            "home" -> run(AgentAction.Home)
            "tap_element" -> {
                val target = step.optString("target", "").trim()
                if (target.isEmpty()) throw ApiBadRequest("缺少 target")
                if (target.length > ApiLimits.MAX_TARGET_CHARS) throw ApiBadRequest("target 过长")
                val signature = step.opt("signature").let { raw ->
                    if (raw == null || raw == JSONObject.NULL) return@let null
                    if (raw !is String) throw ApiBadRequest("signature 必须是字符串")
                    raw.trim().takeIf { it.isNotEmpty() }
                }
                if ((signature?.length ?: 0) > ApiLimits.MAX_SIGNATURE_CHARS) throw ApiBadRequest("signature 过长")
                when (val resolution = runtime.resolveElement(target, signature)) {
                    is ApiElementResolution.Resolved ->
                        run(resolution.action)
                    is ApiElementResolution.Ambiguous ->
                        BatchStepOutcome(false, "当前画面有多个匹配「${resolution.target}」的控件，请用 @编号 指定", "TARGET_AMBIGUOUS")
                    is ApiElementResolution.NotFound ->
                        BatchStepOutcome(false, resolution.hint.ifBlank { "未找到目标控件「${resolution.target}」" }, "TARGET_NOT_FOUND")
                    is ApiElementResolution.Stale ->
                        BatchStepOutcome(false, "页面已变化，目标引用已过期，请重新观测", "STALE_TARGET")
                }
            }
            "open_url" -> {
                val uri = step.optString("uri", "").trim()
                if (uri.isEmpty()) throw ApiBadRequest("缺少 uri")
                if (uri.length > ApiLimits.MAX_URI_CHARS) throw ApiBadRequest("uri 过长")
                val result = runtime.openUrlForBatch(uri, resetStop)
                when {
                    !result.allowed -> BatchStepOutcome(
                        false,
                        result.reason.ifBlank { "深链不在当前作用域允许范围" },
                        "URL_NOT_ALLOWED",
                    )
                    result.errorCode == com.obot.app.agent.ActionErrorCode.BUSY ->
                        BatchStepOutcome(false, result.reason, "BUSY")
                    result.errorCode == com.obot.app.agent.ActionErrorCode.RISK_BLOCKED ->
                        BatchStepOutcome(false, result.reason, "RISK_BLOCKED")
                    !result.ok -> BatchStepOutcome(
                        false,
                        result.reason.ifBlank { "无法打开深链" },
                        "OPEN_URL_FAILED",
                    )
                    else -> BatchStepOutcome(true, result.foregroundPackage, null, result.foregroundPackage)
                }
            }
            else -> throw ApiBadRequest("不支持的 batch 步骤 action：$kind")
        }
    }

    private fun media(request: ApiHttpRequest): ApiHttpResponse {
        return when (request.method) {
            "GET" -> {
                val limit = request.query["limit"]?.toIntOrNull() ?: 20
                when (val result = runtime.listMedia(limit.coerceIn(1, 100))) {
                    is ApiMediaListResult.Ready -> ApiHttpResponse.ok(result.json)
                    is ApiMediaListResult.Missing -> missingPermissionResponse(result.permissionId)
                }
            }
            "POST" -> {
                val stream = request.bodyStream ?: throw ApiBadRequest("缺少媒体二进制流")
                val contentType = request.headers["content-type"]?.substringBefore(';')?.trim()?.lowercase()
                val fileName = request.headers["x-file-name"]?.trim()?.takeIf { it.isNotEmpty() }
                val result = runtime.uploadMedia(stream, request.declaredBodyBytes, contentType, fileName)
                when {
                    result.ok -> ApiHttpResponse.ok(
                        JSONObject()
                            .put("ok", true)
                            .put("media_id", result.mediaId)
                            .put("mime_type", result.mimeType)
                            .put("size_bytes", result.sizeBytes)
                            .put("display_name", result.displayName)
                            .put("content_uri", result.contentUri),
                    )
                    result.errorCode == "UNSUPPORTED_MEDIA_TYPE" ->
                        typedError(400, "UNSUPPORTED_MEDIA_TYPE", result.error)
                    result.errorCode == "TOO_LARGE" -> typedError(413, "TOO_LARGE", result.error)
                    result.errorCode == "BUSY" -> typedError(409, "BUSY", result.error)
                    else -> typedError(400, result.errorCode.ifBlank { "MEDIA_UPLOAD_FAILED" }, result.error)
                }
            }
            else -> methodNotAllowed()
        }
    }

    private fun files(request: ApiHttpRequest): ApiHttpResponse {
        return when (request.method) {
            "DELETE" -> deleteFile(request)
            "POST" -> uploadFile(request)
            else -> methodNotAllowed()
        }
    }

    private fun deleteFile(request: ApiHttpRequest): ApiHttpResponse {
        val path = request.query["path"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ApiBadRequest("缺少 path")
        return when (val result = runtime.deleteManagedFile(path)) {
            is ApiFileDeleteResult.Deleted -> ApiHttpResponse.ok(
                JSONObject()
                    .put("ok", true)
                    .put("deleted", true)
                    .put("path", result.path),
            )
            is ApiFileDeleteResult.Missing -> missingPermissionResponse(result.permissionId)
            is ApiFileDeleteResult.InvalidPath -> typedError(400, "INVALID_PATH", result.message)
            is ApiFileDeleteResult.Forbidden -> typedError(403, "DELETE_NOT_ALLOWED", result.message)
            ApiFileDeleteResult.NotFound -> ApiHttpResponse.error(404, "文件不存在")
            is ApiFileDeleteResult.Failed -> typedError(500, "FILE_DELETE_FAILED", result.message)
        }
    }

    private fun uploadFile(request: ApiHttpRequest): ApiHttpResponse {
        val root = request.query["root"]?.trim()?.lowercase()?.ifEmpty { null } ?: "public"
        if (root != "public" && root != "app") {
            return typedError(400, "INVALID_PATH", "root 仅支持 public 或 app")
        }
        if (root == "public" && !runtime.isAllFilesAccessGranted()) {
            return missingPermissionResponse("files_all")
        }
        val stream = request.bodyStream ?: throw ApiBadRequest("缺少文件二进制流")
        val contentType = request.headers["content-type"]?.substringBefore(';')?.trim()?.lowercase()
        val fileName = request.headers["x-file-name"]?.trim()?.takeIf { it.isNotEmpty() }
        val result = if (root == "app") {
            runtime.writeAppFile(stream, request.declaredBodyBytes, contentType, fileName)
        } else {
            runtime.uploadFile(stream, request.declaredBodyBytes, contentType, fileName)
        }
        return when {
            result.ok -> if (root == "app") {
                ApiHttpResponse.ok(
                    JSONObject()
                        .put("ok", true)
                        .put("display_name", result.displayName)
                        .put("mime_type", result.mimeType)
                        .put("size_bytes", result.sizeBytes)
                        .put("path", result.path.ifBlank { "app/" + result.displayName }),
                )
            } else {
                ApiHttpResponse.ok(
                    JSONObject()
                        .put("ok", true)
                        .put("display_name", result.displayName)
                        .put("mime_type", result.mimeType)
                        .put("size_bytes", result.sizeBytes)
                        .put("content_uri", result.contentUri)
                        .put("path", result.path.ifBlank { "public/Download/" + result.displayName }),
                )
            }
            result.errorCode == "INVALID_CONTENT_LENGTH" || result.errorCode == "INVALID_FILE_NAME" ||
                result.errorCode == "EMPTY_FILE" ->
                typedError(400, result.errorCode, result.error)
            result.errorCode == "TOO_LARGE" -> typedError(413, "TOO_LARGE", result.error)
            result.errorCode == "BUSY" -> typedError(409, "BUSY", result.error)
            result.errorCode == "FILE_IDLE_TIMEOUT" || result.errorCode == "FILE_TOTAL_TIMEOUT" ->
                typedError(408, result.errorCode, result.error)
            else -> typedError(500, result.errorCode.ifBlank { "FILE_WRITE_FAILED" }, result.error)
        }
    }

    private fun filesList(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "GET") return methodNotAllowed()
        val path = request.query["path"] ?: throw ApiBadRequest("缺少 path")
        val limit = request.query["limit"]?.toIntOrNull() ?: 100
        return when (val result = runtime.listManagedFiles(path, limit)) {
            is ApiFilesListResult.Ready -> ApiHttpResponse.ok(result.json)
            is ApiFilesListResult.Missing -> missingPermissionResponse(result.permissionId)
            is ApiFilesListResult.InvalidPath -> typedError(400, "INVALID_PATH", result.message)
            ApiFilesListResult.NotFound -> ApiHttpResponse.error(404, "目录不存在")
            is ApiFilesListResult.Failed -> typedError(500, "FILE_LIST_FAILED", result.message)
        }
    }

    private fun filesRead(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "GET") return methodNotAllowed()
        val path = request.query["path"] ?: throw ApiBadRequest("缺少 path")
        return when (val result = runtime.readManagedFile(path)) {
            is ApiFileReadResult.Found -> ApiHttpResponse(
                200,
                contentType = result.contentType,
                stream = result.stream,
                streamSize = result.sizeBytes,
            )
            is ApiFileReadResult.Missing -> missingPermissionResponse(result.permissionId)
            is ApiFileReadResult.InvalidPath -> typedError(400, "INVALID_PATH", result.message)
            ApiFileReadResult.NotFound -> ApiHttpResponse.error(404, "文件不存在")
        }
    }

    private fun contacts(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "GET") return methodNotAllowed()
        val query = request.query["query"]
        val limit = request.query["limit"]?.toIntOrNull() ?: 50
        val offset = request.query["offset"]?.toIntOrNull() ?: 0
        return when (val result = runtime.queryContacts(query, limit, offset)) {
            is ApiContactsResult.Ready -> ApiHttpResponse.ok(result.json)
            is ApiContactsResult.Missing -> missingPermissionResponse(result.permissionId)
            is ApiContactsResult.Failed -> typedError(500, "CONTACTS_QUERY_FAILED", result.message)
        }
    }

    private fun sms(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "GET") return methodNotAllowed()
        val limit = request.query["limit"]?.toIntOrNull() ?: 50
        val offset = request.query["offset"]?.toIntOrNull() ?: 0
        return when (val result = runtime.querySms(limit, offset)) {
            is ApiSmsResult.Ready -> ApiHttpResponse.ok(result.json)
            is ApiSmsResult.Missing -> missingPermissionResponse(result.permissionId)
            is ApiSmsResult.Failed -> typedError(500, "SMS_QUERY_FAILED", result.message)
        }
    }

    private fun mediaItem(request: ApiHttpRequest, idSegment: String): ApiHttpResponse {
        val mediaId = idSegment.toLongOrNull() ?: return ApiHttpResponse.error(404, "媒体不存在")
        return when (request.method) {
            "GET" -> {
                when (val result = runtime.downloadMedia(mediaId)) {
                    is ApiMediaDownloadResult.Found -> ApiHttpResponse(
                        200,
                        contentType = result.download.contentType,
                        stream = result.download.stream,
                        streamSize = result.download.sizeBytes,
                    )
                    is ApiMediaDownloadResult.Missing -> missingPermissionResponse(result.permissionId)
                    ApiMediaDownloadResult.NotFound -> ApiHttpResponse.error(404, "媒体不存在")
                }
            }
            "DELETE" -> {
                if (!runtime.deleteMedia(mediaId)) return ApiHttpResponse.error(404, "媒体不存在")
                ApiHttpResponse.ok(JSONObject().put("ok", true).put("deleted", true).put("media_id", mediaId))
            }
            else -> methodNotAllowed()
        }
    }

    /** 统一缺权响应（t0180 方案 A）：403 + 结构化字段，不执行原能力。 */
    private fun missingPermissionResponse(permissionId: String): ApiHttpResponse {
        val spec = PermissionRegistry.spec(permissionId)
            ?: return typedError(403, "PERMISSION_REQUIRED", "缺少权限：$permissionId")
        return ApiHttpResponse.json(403, PermissionRegistry.missingJson(spec))
    }

    private fun permissions(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "GET") return methodNotAllowed()
        return ApiHttpResponse.ok(runtime.permissionStatusJson())
    }

    private fun permissionRequest(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "POST") return methodNotAllowed()
        val body = request.bodyJson()
        val permissionId = body.optString("permission").trim()
        if (permissionId.isEmpty()) throw ApiBadRequest("缺少 permission")
        val spec = PermissionRegistry.spec(permissionId)
            ?: return typedError(400, "UNKNOWN_PERMISSION", "未知权限标识：$permissionId")
        return when (runtime.requestOptionalPermission(permissionId)) {
            ApiPermissionRequestOutcome.AlreadyGranted -> ApiHttpResponse.ok(
                JSONObject()
                    .put("ok", true)
                    .put("permission", permissionId)
                    .put("granted", true)
                    .put("launched", false)
                    .put("auth_type", spec.authType.wireName)
                    .put("auth_target", spec.authTarget),
            )
            ApiPermissionRequestOutcome.Launched -> ApiHttpResponse.ok(
                JSONObject()
                    .put("ok", true)
                    .put("permission", permissionId)
                    .put("granted", false)
                    .put("launched", true)
                    .put("auth_type", spec.authType.wireName)
                    .put("auth_target", spec.authTarget),
            )
            ApiPermissionRequestOutcome.UnknownPermission ->
                typedError(400, "UNKNOWN_PERMISSION", "未知权限标识：$permissionId")
            ApiPermissionRequestOutcome.LaunchFailed ->
                typedError(500, "PERMISSION_LAUNCH_FAILED", "拉起授权失败：$permissionId")
            ApiPermissionRequestOutcome.UnsupportedInMinimalMode ->
                typedError(501, "UNSUPPORTED_IN_MINIMAL_MODE", "极简模式不支持该权限：$permissionId")
        }
    }

    private fun notifications(request: ApiHttpRequest): ApiHttpResponse {
        return when (request.method) {
            "GET" -> when (val result = runtime.notificationsList(
                packageName = request.query["package"]?.trim()?.takeIf { it.isNotEmpty() },
                sinceMs = request.query["since_ms"]?.toLongOrNull(),
                limit = (request.query["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 100),
            )) {
                is ApiNotificationsResult.Ready -> ApiHttpResponse.ok(result.json)
                is ApiNotificationsResult.Missing -> missingPermissionResponse(result.permissionId)
            }
            "DELETE" -> {
                runtime.clearNotificationsCache()
                ApiHttpResponse.ok(JSONObject().put("ok", true).put("cleared", true))
            }
            else -> methodNotAllowed()
        }
    }

    private fun cameraCapture(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "POST") return methodNotAllowed()
        return when (val result = runtime.capturePhoto()) {
            is ApiCameraCaptureResult.Captured -> ApiHttpResponse.ok(
                JSONObject()
                    .put("ok", true)
                    .put("path", result.path)
                    .put("size_bytes", result.sizeBytes)
                    .put("mime_type", "image/jpeg"),
            )
            is ApiCameraCaptureResult.Missing -> missingPermissionResponse(result.permissionId)
            is ApiCameraCaptureResult.Failed -> typedError(500, "CAPTURE_FAILED", result.message)
        }
    }

    private fun location(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "GET") return methodNotAllowed()
        return when (val result = runtime.currentLocation()) {
            is ApiLocationResult.Located -> ApiHttpResponse.ok(
                JSONObject()
                    .put("ok", true)
                    .put("latitude", result.latitude)
                    .put("longitude", result.longitude)
                    .put("accuracy_meters", result.accuracyMeters.toDouble())
                    .put("time_ms", result.timeMs),
            )
            is ApiLocationResult.Missing -> missingPermissionResponse(result.permissionId)
            is ApiLocationResult.Unavailable -> typedError(503, "LOCATION_UNAVAILABLE", result.message)
        }
    }

    private fun dialerCall(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "POST") return methodNotAllowed()
        val body = request.bodyJson()
        val number = body.opt("number") as? String ?: throw ApiBadRequest("number 必须是字符串")
        return when (val result = runtime.dialPhone(number)) {
            ApiDialResult.Launched -> ApiHttpResponse.ok(
                JSONObject().put("ok", true).put("launched", true).put("number", number.trim()),
            )
            is ApiDialResult.Missing -> missingPermissionResponse(result.permissionId)
            ApiDialResult.InvalidNumber -> typedError(400, "INVALID_NUMBER", "号码无效")
            ApiDialResult.LaunchFailed -> typedError(500, "DIAL_FAILED", "拨号拉起失败")
        }
    }

    private fun keepAwake(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "POST") return methodNotAllowed()
        val body = request.bodyJson()
        if (!body.has("enabled")) throw ApiBadRequest("缺少 enabled")
        val enabled = body.optBoolean("enabled")
        if (!runtime.setKeepAwake(enabled)) {
            return typedError(500, "KEEP_AWAKE_FAILED", "屏幕保活启停失败")
        }
        return ApiHttpResponse.ok(runtime.screenJson())
    }

    private fun wake(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "POST") return methodNotAllowed()
        val dismissSwipe = request.bodyJson().optBoolean("dismiss_swipe", false)
        val result = runtime.wakeScreen(dismissSwipe)
        val body = JSONObject()
            .put("ok", result.state != "LOCKED_SECURITY_REQUIRED" && result.state != "WAKE_FAILED")
            .put("state", result.state)
            .put("interactive", result.interactive)
            .put("keyguard_locked", result.keyguardLocked)
            .put("keyguard_secure", result.keyguardSecure)
        return when (result.state) {
            "LOCKED_SECURITY_REQUIRED" -> ApiHttpResponse.json(409, body.put("error_code", "LOCKED_SECURITY_REQUIRED"))
            "WAKE_FAILED" -> ApiHttpResponse.json(409, body.put("error_code", "WAKE_FAILED"))
            else -> ApiHttpResponse.ok(body)
        }
    }

    private fun clipboard(request: ApiHttpRequest): ApiHttpResponse {
        return when (request.method) {
            "GET" -> {
                if (runtime.clipboardReadRequiresFocus()) {
                    withAtomicGate { clipboardReadResponse(runtime.clipboardRead()) }
                } else {
                    clipboardReadResponse(runtime.clipboardRead())
                }
            }
            "POST" -> {
                val body = request.bodyJson()
                val text = body.opt("text")
                if (text !is String) throw ApiBadRequest("text 必须是字符串")
                if (text.length > ApiLimits.MAX_CLIPBOARD_CHARS) throw ApiBadRequest("text 过长")
                if (!runtime.clipboardWrite(text)) return ApiHttpResponse.error(500, "写入剪贴板失败")
                // 审计只记动作，不记剪贴板正文。
                auditLog?.append(
                    remoteAddress = request.remoteAddress,
                    method = request.method,
                    path = request.path,
                    status = 200,
                    requestBytes = request.body.size,
                    elapsedMs = 0,
                    extra = JSONObject().put("action", "clipboard_write"),
                )
                ApiHttpResponse.ok(JSONObject().put("ok", true).put("written", true))
            }
            else -> methodNotAllowed()
        }
    }

    private fun clipboardReadResponse(result: ApiClipboardReadResult): ApiHttpResponse =
        when (result) {
            is ApiClipboardReadResult.Read -> ApiHttpResponse.ok(
                JSONObject().put("ok", true).put("text", result.text ?: JSONObject.NULL),
            )
            ApiClipboardReadResult.Busy -> typedError(409, "BUSY", "已有任务或原子操作在执行，请先等待或停止")
            ApiClipboardReadResult.Locked -> typedError(403, "CLIPBOARD_LOCKED", "手机已锁定，无法读取剪贴板")
            ApiClipboardReadResult.TimedOut -> typedError(
                408,
                "CLIPBOARD_TIMEOUT",
                "读取剪贴板超时：未能获得窗口焦点",
            )
            is ApiClipboardReadResult.Unavailable -> typedError(
                503,
                "CLIPBOARD_UNAVAILABLE",
                result.reason.ifBlank { "无法读取剪贴板" },
            )
        }

    private fun memory(request: ApiHttpRequest): ApiHttpResponse {
        return when (request.method) {
            "GET" -> ApiHttpResponse.ok(JSONObject().put("ok", true).put("memory", runtime.memoryJson()))
            "PUT" -> {
                val body = request.bodyJson()
                val key = body.optString("key", "").trim()
                val value = body.opt("value")
                if (value !is String) throw ApiBadRequest("value 必须是字符串")
                ApiMemoryPolicy.putError(key, value)?.let { throw ApiBadRequest(it) }
                if (!runtime.putMemory(key, value)) throw ApiBadRequest("记忆条目已达上限 ${ApiMemoryPolicy.MAX_ENTRIES}")
                ApiHttpResponse.ok(JSONObject().put("ok", true).put("key", key))
            }
            "DELETE" -> {
                val key = (request.query["key"] ?: bodyOrNull(request)?.optString("key").orEmpty()).trim()
                ApiMemoryPolicy.keyError(key)?.let { throw ApiBadRequest(it) }
                val deleted = runtime.deleteMemory(key)
                ApiHttpResponse.ok(JSONObject().put("ok", true).put("deleted", deleted))
            }
            else -> methodNotAllowed()
        }
    }

    private fun backupExport(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "POST") return methodNotAllowed()
        val passphrase = request.bodyJson().optString("passphrase", "")
        if (passphrase.length < com.obot.app.agent.AgentBackup.MIN_PASSPHRASE_LENGTH) {
            throw ApiBadRequest("passphrase 至少 ${com.obot.app.agent.AgentBackup.MIN_PASSPHRASE_LENGTH} 个字符")
        }
        val backup = runtime.exportBackup(passphrase)
            ?: return ApiHttpResponse.error(500, "导出加密备份失败")
        return ApiHttpResponse.ok(JSONObject().put("ok", true).put("backup", backup))
    }

    private fun backupImport(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "POST") return methodNotAllowed()
        val body = request.bodyJson()
        val backup = body.opt("backup")
        if (backup !is String || backup.isBlank()) throw ApiBadRequest("缺少 backup")
        if (backup.length > ApiLimits.MAX_BACKUP_BODY_BYTES) throw ApiBadRequest("backup 过大")
        val passphrase = body.optString("passphrase", "")
        if (passphrase.isEmpty()) throw ApiBadRequest("缺少 passphrase")
        return when (runtime.importBackup(backup, passphrase)) {
            ApiBackupImportResult.OK -> ApiHttpResponse.ok(JSONObject().put("ok", true).put("imported", true))
            ApiBackupImportResult.REJECTED -> typedError(
                400,
                "BACKUP_REJECTED",
                "备份口令错误或文件已损坏，当前配置与偏好保持不变",
            )
        }
    }

    private fun voiceListen(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "POST") return methodNotAllowed()
        val body = request.bodyJson()
        val timeoutMs = if (body.has("timeout_ms")) {
            val raw = body.opt("timeout_ms")
            val parsed = when (raw) {
                is Int -> raw.toLong()
                is Long -> raw
                else -> throw ApiBadRequest("timeout_ms 必须是整数")
            }
            if (parsed !in ApiLimits.MIN_VOICE_LISTEN_TIMEOUT_MS.toLong()..ApiLimits.MAX_VOICE_LISTEN_TIMEOUT_MS.toLong()) {
                throw ApiBadRequest(
                    "timeout_ms 需在 ${ApiLimits.MIN_VOICE_LISTEN_TIMEOUT_MS}..${ApiLimits.MAX_VOICE_LISTEN_TIMEOUT_MS}",
                )
            }
            parsed
        } else {
            ApiLimits.DEFAULT_VOICE_LISTEN_TIMEOUT_MS.toLong()
        }
        runtime.phoneMicPermissionBlock()?.let { spec ->
            return ApiHttpResponse.json(403, PermissionRegistry.missingJson(spec))
        }
        return when (val result = runtime.listenForTranscript(timeoutMs)) {
            is ApiVoiceListenResult.Completed -> ApiHttpResponse.ok(result.transcript.toJson())
            ApiVoiceListenResult.Busy -> typedError(
                409,
                "VOICE_LISTEN_BUSY",
                "已有语音收音进行中，请等待或停止后再试",
            )
            ApiVoiceListenResult.StartFailed -> typedError(
                503,
                "VOICE_LISTEN_FAILED",
                "收音启动失败，请检查麦克风、外设连接或录音权限后重试",
            )
        }
    }

    private fun clearRuntimeLogs(): ApiHttpResponse = withAtomicGate {
        when (runtime.clearRuntimeLogs()) {
            null -> typedError(409, "BUSY", "已有任务或原子操作在执行，请先等待或停止")
            false -> ApiHttpResponse.error(500, "清空运行日志失败")
            true -> ApiHttpResponse.ok(JSONObject().put("ok", true).put("cleared", true))
        }
    }

    private fun typedError(
        status: Int,
        code: String,
        message: String,
        extra: JSONObject? = null,
    ): ApiHttpResponse {
        val json = JSONObject().put("ok", false).put("error_code", code).put("error", message)
        extra?.keys()?.forEach { key -> json.put(key, extra.get(key)) }
        return ApiHttpResponse.json(status, json)
    }

    private fun ApiVoiceTranscript.toJson(): JSONObject = JSONObject()
        .put("ok", true)
        .put("transcript", text)
        .put("final", final)
        .put("timed_out", timedOut)
        .put("at_ms", atMs ?: JSONObject.NULL)

    private fun writeAction(request: ApiHttpRequest, block: () -> Boolean): ApiHttpResponse {
        if (request.method != "POST") return methodNotAllowed()
        val ok = block()
        return if (ok) ApiHttpResponse.ok() else ApiHttpResponse.error(400, "操作未执行：外设未连接或当前状态不允许")
    }

    private fun firmwareUpgrade(request: ApiHttpRequest): ApiHttpResponse {
        if (request.method != "POST") return methodNotAllowed()
        if (gate.isBusy() || runtime.isExecutionBusy()) {
            return ApiHttpResponse.error(409, "已有任务、原子操作或无线升级在执行，请稍后再试")
        }
        val accepted = runtime.upgradePeripheralFirmware()
        return if (accepted) {
            ApiHttpResponse.json(202, JSONObject()
                .put("status", "running")
                .put("poll", "/v1/peripheral"))
        } else {
            ApiHttpResponse.error(400, "内置固件不可用、外设未连接或当前状态不允许升级")
        }
    }

    private fun readOnly(request: ApiHttpRequest, block: () -> ApiHttpResponse): ApiHttpResponse =
        if (request.method == "GET") block() else methodNotAllowed()

    private fun methodNotAllowed(): ApiHttpResponse = ApiHttpResponse.error(405, "请求方法不支持")

    private fun findTask(id: String): ApiTaskView? = synchronized(lock) { tasks[id] }

    private fun updateTask(id: String, transform: (ApiTaskView) -> ApiTaskView) {
        synchronized(lock) {
            tasks[id]?.let { tasks[id] = transform(it) }
        }
    }

    private fun bodyOrNull(request: ApiHttpRequest): JSONObject? =
        if (request.body.isEmpty()) null else request.bodyJson()

    private fun coordinate(body: JSONObject, key: String): Int {
        if (!body.has(key)) throw ApiBadRequest("缺少 $key")
        val value = body.optInt(key, Int.MIN_VALUE)
        if (value !in 0..1000) throw ApiBadRequest("$key 需在 0..1000")
        return value
    }

    private fun configJson(config: AgentConfig): JSONObject = JSONObject()
        .put("scope_mode", config.scopeMode.name)
        .put("announce_steps", config.announceSteps)
        .put("execution_limit_mode", config.executionLimitMode.name)
        .put("max_steps", config.maxSteps)
        .put("max_duration_sec", config.maxDurationSec)
        .put("stuck_threshold", config.stuckThreshold)
        .put("capture_short_side", config.captureMaxShortSide)
        .put("max_history", config.maxHistory)
        .put("history_max_age_days", config.historyMaxAgeDays)
        .put("runtime_log_quota_mb", config.runtimeLogQuotaMb)
        .put("computer_control_enabled", config.apiEnabled)
        .put("api_enabled", config.apiEnabled)
        .put("api_port", config.apiPort)
        .put("risk_guard_enabled", config.riskGuardEnabled)
        .put("voice_source_mode", config.voiceSourceMode.name)
        .put("device_id", config.deviceId)
        .put("device_name", config.deviceName)

    private fun profileJson(profile: VlmProfile): JSONObject = JSONObject()
        .put("id", profile.id)
        .put("display_name", profile.displayName)
        .put("template", profile.template.name)
        .put("base_url", profile.baseUrl)
        .put("api_key_configured", profile.apiKey.isNotBlank())
        .put("model", profile.model)

    private fun profileFromJson(body: JSONObject): VlmProfile = VlmProfile(
        id = body.optString("id").takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(),
        displayName = body.optString("display_name", "").trim(),
        template = body.optString("template").takeIf { it.isNotBlank() }?.let {
            runCatching { VlmTemplate.valueOf(it.uppercase()) }.getOrNull()
                ?: throw ApiBadRequest(
                    "template 仅支持 " + com.obot.app.agent.VlmTemplate.entries.joinToString("/") { it.name },
                )
        } ?: VlmTemplate.CUSTOM_OPENAI_COMPATIBLE,
        baseUrl = body.optString("base_url", "").trim(),
        apiKey = body.optString("api_key", ""),
        model = body.optString("model", "").trim(),
    )

    private fun logSummaryJson(summary: com.obot.app.agent.RuntimeLogTaskSummary): JSONObject = JSONObject()
        .put("task_id", summary.taskId)
        .put("goal", summary.goal)
        .put("status", summary.status)
        .put("model", summary.model)
        .put("started_at_ms", summary.startedAtMs)
        .put("ended_at_ms", summary.endedAtMs ?: JSONObject.NULL)
        .put("step_count", summary.stepCount)
        .put("bytes", summary.bytes)

    private fun actionType(action: AgentAction): String = when (action) {
        is AgentAction.Tap -> "tap"
        is AgentAction.LongPress -> "long_press"
        is AgentAction.Swipe -> "swipe"
        is AgentAction.Pinch -> "pinch"
        is AgentAction.DoubleTap -> "double_tap"
        is AgentAction.Drag -> "drag"
        is AgentAction.Type -> "type"
        is AgentAction.Key -> "key"
        is AgentAction.Launch -> "launch"
        is AgentAction.TapElement -> "tap_element"
        is AgentAction.Wait -> "wait"
        AgentAction.Back -> "back"
        AgentAction.Home -> "home"
        else -> "other"
    }

    private fun String.isTerminal(): Boolean = this in setOf(
        "finished", "finished_partial", "finished_blocked", "blocked_goal", "blocked_risk",
        "blocked_stale", "blocked_decision", "blocked_execution", "stopped_stuck",
        "blocked_non_multimodal", "stopped", "max_steps", "max_time", "rejected",
    )

    private class ApiBadRequest(message: String) : Exception(message)

    internal data class ApiRouteSpec(
        val methods: Set<String>,
        val template: String,
        val params: List<String> = emptyList(),
        val successStatus: Int = 200,
    )

    companion object {
        const val MAX_GOAL_CHARS = 4_000
        const val MAX_TEXT_CHARS = 4_000
        const val MAX_TASKS = 100
        const val DEVICE_ID = "device_id"
        const val DEVICE_NAME = "device_name"
        const val DEVICE_EDITION = "edition"

        /** bridge 变体已删除（t0182），构建变体恒为 standalone。 */
        const val EDITION_STANDALONE = "standalone"

        /**
         * 端点、许可方法、请求参数与成功状态的单一事实来源。
         * [route] 先按本表做存在性/方法门禁再分发处理器；Skill 契约测试与
         * 未注册方法 405 探针均从本表派生，新增端点必须先在此登记。
         */
        val ROUTE_SPECS: List<ApiRouteSpec> = listOf(
            ApiRouteSpec(setOf("GET"), "/v1/health"),
            ApiRouteSpec(
                setOf("GET", "PATCH"), "/v1/device",
                listOf("device_name"),
            ),
            ApiRouteSpec(setOf("GET", "POST"), "/v1/tasks", listOf("goal"), successStatus = 202),
            ApiRouteSpec(setOf("GET"), "/v1/tasks/current"),
            ApiRouteSpec(setOf("POST"), "/v1/tasks/stop"),
            ApiRouteSpec(setOf("GET"), "/v1/tasks/{task_id}"),
            ApiRouteSpec(setOf("POST"), "/v1/tasks/{task_id}/reply", listOf("answer"), successStatus = 202),
            ApiRouteSpec(setOf("POST"), "/v1/tasks/{task_id}/stop"),
            ApiRouteSpec(setOf("GET"), "/v1/screenshot", listOf("max_short_side", "quality")),
            ApiRouteSpec(setOf("GET"), "/v1/apps", listOf("query")),
            ApiRouteSpec(setOf("GET"), "/v1/readiness"),
            ApiRouteSpec(setOf("GET"), "/v1/audit", listOf("limit")),
            ApiRouteSpec(setOf("GET"), "/v1/observation", listOf("include_screenshot")),
            ApiRouteSpec(setOf("POST"), "/v1/actions/tap", listOf("x", "y")),
            ApiRouteSpec(setOf("POST"), "/v1/actions/tap_element", listOf("target", "signature")),
            ApiRouteSpec(setOf("POST"), "/v1/actions/wait", listOf("ms")),
            ApiRouteSpec(setOf("POST"), "/v1/actions/open_url", listOf("uri")),
            ApiRouteSpec(setOf("POST"), "/v1/actions/long_press", listOf("x", "y", "duration_ms")),
            ApiRouteSpec(
                setOf("POST"), "/v1/actions/swipe",
                listOf("direction", "magnitude", "duration_ms", "x1", "y1", "x2", "y2"),
            ),
            ApiRouteSpec(setOf("POST"), "/v1/actions/type", listOf("text", "clear_first", "submit", "x", "y")),
            ApiRouteSpec(setOf("POST"), "/v1/actions/pinch", listOf("x", "y", "direction", "magnitude")),
            ApiRouteSpec(setOf("POST"), "/v1/actions/double_tap", listOf("x", "y", "interval_ms")),
            ApiRouteSpec(
                setOf("POST"), "/v1/actions/drag",
                listOf("x1", "y1", "x2", "y2", "hold_ms", "duration_ms"),
            ),
            ApiRouteSpec(
                setOf("POST"), "/v1/actions/batch",
                listOf("steps", "expect_package", "include_observation", "include_screenshot"),
            ),
            ApiRouteSpec(setOf("GET"), "/v1/permissions"),
            ApiRouteSpec(setOf("POST"), "/v1/permissions/request", listOf("permission")),
            ApiRouteSpec(setOf("GET", "POST"), "/v1/media", listOf("limit")),
            ApiRouteSpec(setOf("POST", "DELETE"), "/v1/files", listOf("x-file-name", "content-length", "content-type", "root", "path")),
            ApiRouteSpec(setOf("GET"), "/v1/files/list", listOf("path", "limit")),
            ApiRouteSpec(setOf("GET"), "/v1/files/read", listOf("path")),
            ApiRouteSpec(setOf("GET"), "/v1/contacts", listOf("query", "limit", "offset")),
            ApiRouteSpec(setOf("GET"), "/v1/sms", listOf("limit", "offset")),
            ApiRouteSpec(setOf("POST"), "/v1/camera/capture"),
            ApiRouteSpec(setOf("GET"), "/v1/location"),
            ApiRouteSpec(setOf("POST"), "/v1/dialer/call", listOf("number")),
            ApiRouteSpec(setOf("GET", "DELETE"), "/v1/media/{media_id}"),
            ApiRouteSpec(setOf("GET", "DELETE"), "/v1/notifications", listOf("package", "since_ms", "limit")),
            ApiRouteSpec(setOf("GET"), "/v1/screen"),
            ApiRouteSpec(setOf("POST"), "/v1/screen/keep_awake", listOf("enabled")),
            ApiRouteSpec(setOf("POST"), "/v1/screen/wake", listOf("dismiss_swipe")),
            ApiRouteSpec(setOf("POST"), "/v1/actions/key", listOf("combo")),
            ApiRouteSpec(setOf("POST"), "/v1/actions/launch", listOf("package")),
            ApiRouteSpec(setOf("POST"), "/v1/actions/back"),
            ApiRouteSpec(setOf("POST"), "/v1/actions/home"),
            ApiRouteSpec(setOf("GET"), "/v1/peripheral"),
            ApiRouteSpec(setOf("POST"), "/v1/peripheral/connect"),
            ApiRouteSpec(setOf("POST"), "/v1/peripheral/disconnect"),
            ApiRouteSpec(setOf("POST"), "/v1/peripheral/unpair"),
            ApiRouteSpec(setOf("POST"), "/v1/peripheral/firmware-upgrade", successStatus = 202),
            ApiRouteSpec(setOf("GET"), "/v1/wake-words"),
            ApiRouteSpec(setOf("POST"), "/v1/wake-words/select", listOf("word_id")),
            ApiRouteSpec(setOf("POST"), "/v1/speech", listOf("text")),
            ApiRouteSpec(setOf("POST"), "/v1/voice/listen", listOf("timeout_ms")),
            ApiRouteSpec(setOf("GET"), "/v1/voice/transcript"),
            ApiRouteSpec(setOf("GET", "POST"), "/v1/clipboard", listOf("text")),
            ApiRouteSpec(setOf("GET", "PUT", "DELETE"), "/v1/memory", listOf("key", "value")),
            ApiRouteSpec(setOf("POST"), "/v1/backup/export", listOf("passphrase")),
            ApiRouteSpec(setOf("POST"), "/v1/backup/import", listOf("backup", "passphrase")),
            ApiRouteSpec(setOf("GET", "DELETE"), "/v1/history"),
            ApiRouteSpec(
                setOf("GET", "PATCH", "POST"), "/v1/settings",
                listOf(
                    "scope_mode", "announce_steps", "execution_limit_mode", "max_steps", "max_duration_sec",
                    "stuck_threshold", "capture_short_side", "max_history", "history_max_age_days",
                    "runtime_log_quota_mb", "risk_guard_enabled", "pointer_policy", "theme_mode",
                    "api_port", "api_enabled", "voice_source_mode",
                ),
            ),
            ApiRouteSpec(
                setOf("GET", "POST"), "/v1/vlm-profiles",
                listOf("id", "display_name", "template", "base_url", "api_key", "model"),
            ),
            ApiRouteSpec(setOf("DELETE"), "/v1/vlm-profiles/{id}"),
            ApiRouteSpec(setOf("POST"), "/v1/vlm-profiles/{id}/activate"),
            ApiRouteSpec(setOf("POST"), "/v1/vlm-profiles/{id}/probe"),
            ApiRouteSpec(setOf("GET", "DELETE"), "/v1/runtime-logs"),
            ApiRouteSpec(setOf("GET"), "/v1/runtime-logs/{task_id}"),
            ApiRouteSpec(setOf("GET"), "/v1/runtime-logs/{task_id}/screenshots/{step}"),
        )

        internal fun matchesRouteTemplate(template: String, v1Segments: List<String>): Boolean {
            val templateSegments = template.trim('/').split('/').filter { it.isNotEmpty() }.drop(1)
            if (templateSegments.size != v1Segments.size) return false
            return templateSegments.zip(v1Segments).all { (expected, actual) ->
                expected.startsWith("{") && expected.endsWith("}") || expected == actual
            }
        }
    }
}
