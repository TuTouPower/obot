package com.obot.app.agent

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

/** 单任务运行日志摘要，供只读查询与设置页容量展示复用。 */
internal data class RuntimeLogTaskSummary(
    val taskId: String,
    val goal: String,
    val status: String,
    val model: String,
    val startedAtMs: Long,
    val endedAtMs: Long?,
    val stepCount: Int,
    val bytes: Long,
)

/** 单任务完整留存内容：结构化步骤日志原文与逐步截图字节。 */
internal data class RuntimeLogTask(
    val summary: RuntimeLogTaskSummary,
    val stepsJsonl: String,
    val screenshots: Map<Int, ByteArray>,
)

/**
 * 单任务轻量元数据：只含摘要、步骤日志原文与可下载截图步骤号，
 * 绝不读取 JPEG 字节；供 HTTP 列表接口在长任务上避免整任务截图入堆。
 */
internal data class RuntimeLogTaskMeta(
    val summary: RuntimeLogTaskSummary,
    val stepsJsonl: String,
    val screenshotSteps: List<Int>,
)

internal data class RuntimeLogUsage(
    val usedBytes: Long,
    val quotaBytes: Long,
)

/** 供后续开放 API（t0125）直接复用的只读查询面。 */
internal interface RuntimeLogReader {
    fun listTasks(): List<RuntimeLogTaskSummary>
    fun readTask(taskId: String): RuntimeLogTask?

    /** 只读元数据：列步骤号与日志原文，不读取任何截图字节。 */
    fun readTaskMeta(taskId: String): RuntimeLogTaskMeta?
    fun readScreenshot(taskId: String, step: Int): ByteArray?
    fun usage(): RuntimeLogUsage
}

/** 运行期逐步日志落盘钩子；实现方不得阻塞动作执行路径。 */
internal interface RuntimeLogSink {
    fun start(goal: String, startedAtMs: Long): String

    fun step(
        taskId: String,
        step: Int,
        frame: AgentFrame,
        observation: ObservationView,
        decision: Decision,
        previous: RuntimeStepSnapshot?,
        tools: Set<HarnessTool>,
    )

    fun blocked(
        taskId: String,
        step: Int,
        kind: String,
        reason: String,
        snapshot: UiSnapshot?,
        frame: AgentFrame?,
    )

    fun finish(taskId: String, result: RunResult, finalSnapshot: RuntimeStepSnapshot, endedAtMs: Long)

    fun fail(taskId: String, error: Throwable, finalSnapshot: RuntimeStepSnapshot, endedAtMs: Long)
}

/** 单步上下文快照：上一步动作、诚实回执、护栏与停滞计数，随下一步落盘补齐完整轨迹。 */
internal data class RuntimeStepSnapshot(
    val actionSummary: String? = null,
    val receiptSummary: String? = null,
    val outcomeTier: String? = null,
    val screenChanged: Boolean? = null,
    val guardReason: String? = null,
    val stuckCount: Int = 0,
)

internal data class RuntimeLogEnforcement(
    val bytesAfter: Long,
    val removedTaskIds: List<String>,
    val trimmedFiles: List<String>,
)

/**
 * 端侧运行日志与逐步截图留存：按任务目录落盘到应用私有目录，
 * 日志与截图字节合并计入同一容量上限，写入后按最旧任务优先滚动淘汰。
 * 所有写盘与裁剪经单线程后台队列串行完成，绝不阻塞动作执行与 UI 主线程。
 */
internal class RuntimeLogStore(
    val root: File,
    private val quotaBytes: () -> Long,
    private val ioExecutor: Executor = defaultRuntimeLogExecutor(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : RuntimeLogReader {
    private val lock = Any()

    @Volatile
    private var activeTaskId: String? = null

    // 内存体积索引与配额缓存：首次使用时一次性对账，之后按写盘增量累加，避免每步递归统计与解密配置。
    private var cachedQuotaBytes: Long? = null
    private var indexTotalBytes: Long = 0L
    private val indexBytesByTask = mutableMapOf<String, Long>()
    private var indexInitialized = false
    private val stepAttempts = mutableMapOf<Pair<String, Int>, Int>()
    private val attemptSeededTasks = mutableSetOf<String>()

    fun beginTask(
        goal: String,
        model: String,
        baseUrl: String,
        startedAtMs: Long,
        taskId: String = UUID.randomUUID().toString(),
    ): String {
        activeTaskId = taskId
        execute {
            refreshQuotaLocked()
            stepAttempts.keys.removeAll { it.first == taskId }
            attemptSeededTasks.remove(taskId)
            val dir = taskDir(taskId).apply { mkdirs() }
            writeMeta(
                dir,
                JSONObject()
                    .put("task_id", taskId)
                    .put("goal", goal)
                    .put("model", model)
                    .put("base_url", baseUrl)
                    .put("started_at_ms", startedAtMs)
                    .put("ended_at_ms", JSONObject.NULL)
                    .put("status", STATUS_RUNNING)
                    .put("reply", "")
                    .put("blocked_reason", ""),
            )
            appendLine(
                dir,
                JSONObject()
                    .put("kind", KIND_TASK_START)
                    .put("at_ms", startedAtMs)
                    .put("goal", goal)
                    .put("model", model)
                    .put("base_url", baseUrl),
            )
            enforceLocked(activeTaskId)
        }
        return taskId
    }

    fun appendStep(
        taskId: String,
        step: Int,
        frame: AgentFrame,
        observation: ObservationView,
        decision: Decision,
        previous: RuntimeStepSnapshot?,
        tools: Set<HarnessTool>,
        atMs: Long = clockMs(),
        model: String = "",
        baseUrl: String = "",
    ) {
        execute {
            val dir = taskDir(taskId).apply { mkdirs() }
            val screenshotName = nextStepFileName(taskId, step, dir)
            val journalModel = model.ifBlank { metaString(dir, "model") }
            val journalBaseUrl = baseUrl.ifBlank { metaString(dir, "base_url") }
            val screenshotLine = writeScreenshot(dir, screenshotName, frame.jpegBase64)
            val line = JSONObject()
                .put("kind", KIND_STEP)
                .put("step", step)
                .put("at_ms", atMs)
                .put("task_id", taskId)
                .put("model", journalModel)
                .put("base_url", journalBaseUrl)
                .put("frame_seq", frame.seq)
                .put("digest", frame.digest)
                .put("width", frame.width)
                .put("height", frame.height)
                .put("captured_at_ms", frame.capturedAtMs)
                .put("foreground_package", observation.foregroundPackage)
                .put("foreground_label", observation.foregroundLabel)
                .put("tier", observation.tier.name)
                .put("locked", observation.locked)
                .put("secure_frame", observation.secureFrame)
                .put("password_field", observation.passwordField)
                .put("elements", JSONArray(observation.elements))
                .put("omitted_element_count", observation.omittedElementCount)
                .put("window_summary", observation.windowSummary)
                .put("last_action_summary", observation.lastActionSummary.orEmpty())
                .put("screen_changed_since_last_action", observation.screenChangedSinceLastAction ?: JSONObject.NULL)
                .put("receipt_summary", observation.lastReceiptSummary.orEmpty())
                .put("outcome_tier", observation.lastOutcomeTier?.name ?: JSONObject.NULL)
                .put("thought", decision.thought)
                .put("raw_response", decision.rawResponse ?: JSONObject.NULL)
                .put("parsed_actions", JSONArray(decision.resolvedActions().map(ActionChaining::formatAction)))
                .put("risk", decision.risk)
                .put("error", decision.error ?: JSONObject.NULL)
                .put("action_error", decision.actionError?.message ?: JSONObject.NULL)
                .put("ask_user", decision.askUser ?: JSONObject.NULL)
                .put("reply", decision.reply ?: JSONObject.NULL)
                .put("notes", JSONArray(decision.notes))
                .put("progress", decision.progress ?: JSONObject.NULL)
                .put("tools", JSONArray(tools.map { it.actionType }.sorted()))
                .put("screenshot", screenshotLine)
            previous?.let { snapshot ->
                line.put("previous_action_summary", snapshot.actionSummary.orEmpty())
                    .put("previous_receipt_summary", snapshot.receiptSummary.orEmpty())
                    .put("previous_outcome_tier", snapshot.outcomeTier ?: JSONObject.NULL)
                    .put("previous_screen_changed", snapshot.screenChanged ?: JSONObject.NULL)
                    .put("guard_reason", snapshot.guardReason ?: JSONObject.NULL)
                    .put("stuck_count", snapshot.stuckCount)
            }
            appendLine(dir, line)
            enforceLocked(taskId)
        }
    }

    fun appendBlocked(
        taskId: String,
        step: Int,
        kind: String,
        reason: String,
        snapshot: UiSnapshot?,
        frame: AgentFrame?,
        atMs: Long = clockMs(),
    ) {
        execute {
            val dir = taskDir(taskId).apply { mkdirs() }
            val line = JSONObject()
                .put("kind", KIND_BLOCKED)
                .put("blocked_kind", kind)
                .put("step", step)
                .put("at_ms", atMs)
                .put("reason", reason)
            snapshot?.let { snap ->
                line.put("foreground_package", snap.foregroundPackage)
                    .put("locked", snap.locked)
                    .put("secure_frame", snap.secureFrame)
                    .put("password_field", snap.passwordField)
                    .put("suspicious_text_present", snap.suspiciousText.isNotBlank())
            }
            frame?.let { shot ->
                val name = nextStepFileName(taskId, step, dir)
                line.put("screenshot", writeScreenshot(dir, name, shot.jpegBase64))
                    .put("digest", shot.digest)
                    .put("frame_seq", shot.seq)
            }
            appendLine(dir, line)
            enforceLocked(taskId)
        }
    }

    fun finishTask(
        taskId: String,
        result: RunResult,
        finalSnapshot: RuntimeStepSnapshot,
        endedAtMs: Long = clockMs(),
    ) {
        finishInternal(taskId, result, finalSnapshot, endedAtMs, error = null)
    }

    fun failTask(
        taskId: String,
        error: Throwable,
        finalSnapshot: RuntimeStepSnapshot,
        endedAtMs: Long = clockMs(),
    ) {
        finishInternal(
            taskId,
            RunResult(STATUS_FAILED, blockedReason = error.message ?: error.javaClass.simpleName),
            finalSnapshot,
            endedAtMs,
            error = error,
        )
    }

    private fun finishInternal(
        taskId: String,
        result: RunResult,
        finalSnapshot: RuntimeStepSnapshot,
        endedAtMs: Long,
        error: Throwable?,
    ) {
        execute {
            val dir = taskDir(taskId).apply { mkdirs() }
            val meta = readMeta(dir)
            meta.put("ended_at_ms", endedAtMs)
                .put("status", result.status)
                .put("reply", result.reply)
                .put("blocked_reason", result.blockedReason)
                .put("steps_completed", result.stepsExecuted)
            writeMeta(dir, meta)
            val line = JSONObject()
                .put("kind", KIND_TASK_END)
                .put("at_ms", endedAtMs)
                .put("status", result.status)
                .put("reply", result.reply)
                .put("blocked_reason", result.blockedReason)
                .put("steps_executed", result.stepsExecuted)
                .put("notes", JSONArray(result.notes))
                .put("progress", result.noteProgress ?: JSONObject.NULL)
                .put("final_action_summary", finalSnapshot.actionSummary.orEmpty())
                .put("final_receipt_summary", finalSnapshot.receiptSummary.orEmpty())
                .put("final_outcome_tier", finalSnapshot.outcomeTier ?: JSONObject.NULL)
                .put("guard_reason", finalSnapshot.guardReason ?: JSONObject.NULL)
                .put("stuck_count", finalSnapshot.stuckCount)
            error?.let { line.put("error", it.message ?: it.javaClass.simpleName).put("error_type", it.javaClass.name) }
            appendLine(dir, line)
            // 收尾写入仍以本任务为活跃目录执行滚动裁剪，避免整目录被当作最旧任务删除。
            enforceLocked(taskId)
            if (activeTaskId == taskId) activeTaskId = null
            stepAttempts.keys.removeAll { it.first == taskId }
            attemptSeededTasks.remove(taskId)
        }
    }

    fun clearAll() {
        val clearing = java.util.concurrent.FutureTask {
            synchronized(lock) {
                try {
                    check(root.deleteRecursively()) { "删除运行日志目录失败" }
                    check(root.mkdirs() || root.isDirectory) { "创建运行日志目录失败" }
                } finally {
                    rebuildIndexLocked()
                    stepAttempts.clear()
                    attemptSeededTasks.clear()
                }
            }
        }
        ioExecutor.execute(clearing)
        try {
            clearing.get(10, java.util.concurrent.TimeUnit.SECONDS)
        } catch (error: java.util.concurrent.ExecutionException) {
            throw error.cause ?: error
        } catch (error: java.util.concurrent.TimeoutException) {
            clearing.cancel(false)
            throw error
        }
    }

    fun enforceQuota(): RuntimeLogEnforcement = synchronized(lock) {
        refreshQuotaLocked()
        enforceLocked(activeTaskId)
    }

    /** 流式写 ZIP 并返回已写条目数，调用方无需为计数整包回读。 */
    fun exportZip(output: OutputStream): Int {
        awaitIdle()
        return synchronized(lock) {
            var count = 0
            ZipOutputStream(output.buffered()).use { zip ->
                zip.setLevel(java.util.zip.Deflater.DEFAULT_COMPRESSION)
                listTaskDirs().forEach { dir ->
                    taskFiles(dir).forEach { file ->
                        val entryName = "${dir.name}/${file.name}"
                        zip.putNextEntry(ZipEntry(entryName))
                        BufferedInputStream(FileInputStream(file)).use { it.copyTo(zip) }
                        zip.closeEntry()
                        count++
                    }
                }
                zip.finish()
            }
            count
        }
    }

    override fun listTasks(): List<RuntimeLogTaskSummary> = synchronized(lock) {
        listTaskDirs()
            .mapNotNull(::readSummary)
            .sortedByDescending { it.startedAtMs }
    }

    override fun readTask(taskId: String): RuntimeLogTask? = synchronized(lock) {
        val dir = taskDir(taskId)
        if (!dir.isDirectory) return@synchronized null
        val summary = readSummary(dir) ?: return@synchronized null
        val steps = File(dir, STEPS_FILE).takeIf { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
        val screenshots = stepFiles(dir)
            .sortedWith(compareBy({ stepNumberOf(it.name) }, { stepAttemptOf(it.name) }))
            .associate { file -> stepNumberOf(file.name) to file.readBytes() }
        RuntimeLogTask(summary, steps, screenshots)
    }

    override fun readTaskMeta(taskId: String): RuntimeLogTaskMeta? = synchronized(lock) {
        val dir = taskDir(taskId)
        if (!dir.isDirectory) return@synchronized null
        val summary = readSummary(dir) ?: return@synchronized null
        val steps = File(dir, STEPS_FILE).takeIf { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
        RuntimeLogTaskMeta(
            summary = summary,
            stepsJsonl = steps,
            screenshotSteps = stepFiles(dir).map { stepNumberOf(it.name) }.filter { it >= 0 }.distinct().sorted(),
        )
    }

    override fun readScreenshot(taskId: String, step: Int): ByteArray? = synchronized(lock) {
        // 同一步多次尝试时返回最新尝试帧，保证回读到重试后的画面。
        stepFiles(taskDir(taskId))
            .filter { stepNumberOf(it.name) == step }
            .maxByOrNull { stepAttemptOf(it.name) }
            ?.takeIf { it.isFile }
            ?.readBytes()
    }

    override fun usage(): RuntimeLogUsage = synchronized(lock) {
        ensureIndexLocked()
        RuntimeLogUsage(indexTotalBytes, resolvedQuotaBytes())
    }

    internal fun awaitIdle() {
        val latch = java.util.concurrent.CountDownLatch(1)
        execute { latch.countDown() }
        latch.await(10, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun execute(task: () -> Unit) {
        ioExecutor.execute {
            synchronized(lock) {
                runCatching(task).onFailure { error ->
                    android.util.Log.w(TAG, "运行日志落盘失败", error)
                }
            }
        }
    }

    private fun enforceLocked(active: String?): RuntimeLogEnforcement {
        ensureIndexLocked()
        val quota = resolvedQuotaBytes()
        if (indexTotalBytes <= quota) {
            return RuntimeLogEnforcement(indexTotalBytes, emptyList(), emptyList())
        }
        val enforcement = RuntimeLogRetention.enforce(root, quota, active)
        rebuildIndexLocked()
        stepAttempts.keys.removeAll { it.first !in indexBytesByTask }
        attemptSeededTasks.retainAll(indexBytesByTask.keys)
        return enforcement.copy(bytesAfter = indexTotalBytes)
    }

    private fun resolvedQuotaBytes(): Long = cachedQuotaBytes ?: quotaBytes().also { cachedQuotaBytes = it }

    private fun refreshQuotaLocked() {
        cachedQuotaBytes = quotaBytes()
    }

    private fun ensureIndexLocked() {
        if (!indexInitialized) rebuildIndexLocked()
    }

    private fun rebuildIndexLocked() {
        indexBytesByTask.clear()
        var total = 0L
        root.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                val size = RuntimeLogRetention.totalBytes(child)
                indexBytesByTask[child.name] = size
                total += size
            } else if (child.isFile) {
                total += child.length()
            }
        }
        indexTotalBytes = total
        indexInitialized = true
    }

    private fun addIndexedBytesLocked(taskId: String, delta: Long) {
        if (delta == 0L) return
        indexTotalBytes += delta
        indexBytesByTask[taskId] = (indexBytesByTask[taskId] ?: 0L) + delta
    }

    private fun nextStepFileName(taskId: String, step: Int, dir: File): String {
        ensureAttemptsSeededLocked(taskId, dir)
        val key = taskId to step
        val attempt = (stepAttempts[key] ?: 0) + 1
        stepAttempts[key] = attempt
        return stepFileName(step, attempt)
    }

    private fun ensureAttemptsSeededLocked(taskId: String, dir: File) {
        if (!attemptSeededTasks.add(taskId)) return
        dir.listFiles { file ->
            file.isFile && file.name.startsWith(STEP_PREFIX) && file.name.endsWith(STEP_SUFFIX)
        }?.forEach { file ->
            val step = stepNumberOf(file.name)
            if (step >= 0) {
                val key = taskId to step
                stepAttempts[key] = maxOf(stepAttempts[key] ?: 0, stepAttemptOf(file.name))
            }
        }
    }

    private fun taskDir(taskId: String): File = File(root, taskId)

    private fun listTaskDirs(): List<File> =
        root.listFiles { file -> file.isDirectory }?.toList().orEmpty()

    private fun taskFiles(dir: File): List<File> =
        dir.listFiles { file -> file.isFile }?.sortedBy { it.name }.orEmpty()

    private fun stepFiles(dir: File): List<File> =
        taskFiles(dir).filter { it.name.startsWith(STEP_PREFIX) && it.name.endsWith(STEP_SUFFIX) }

    private fun readSummary(dir: File): RuntimeLogTaskSummary? {
        ensureIndexLocked()
        val meta = readMeta(dir)
        val taskId = meta.optString("task_id", dir.name).ifBlank { dir.name }
        val startedAtMs = meta.optLong("started_at_ms", dir.lastModified())
        val endedAt = if (meta.isNull("ended_at_ms")) null else meta.optLong("ended_at_ms")
        return RuntimeLogTaskSummary(
            taskId = taskId,
            goal = meta.optString("goal", ""),
            status = meta.optString("status", STATUS_UNKNOWN),
            model = meta.optString("model", ""),
            startedAtMs = startedAtMs,
            endedAtMs = endedAt,
            stepCount = countStepLines(dir),
            bytes = indexBytesByTask[dir.name] ?: RuntimeLogRetention.dirSize(dir),
        )
    }

    private fun countStepLines(dir: File): Int {
        val log = File(dir, STEPS_FILE).takeIf { it.isFile } ?: return 0
        return log.useLines { lines ->
            lines.count { line ->
                runCatching { JSONObject(line).optString("kind") == KIND_STEP }.getOrDefault(false)
            }
        }
    }

    private fun readMeta(dir: File): JSONObject {
        val file = File(dir, META_FILE)
        return if (file.isFile) {
            runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrElse { JSONObject() }
        } else {
            JSONObject()
        }
    }

    private fun metaString(dir: File, key: String): String = readMeta(dir).optString(key, "")

    private fun writeMeta(dir: File, meta: JSONObject) {
        ensureIndexLocked()
        val target = File(dir, META_FILE)
        val before = target.takeIf { it.isFile }?.length() ?: 0L
        val temp = File.createTempFile(META_FILE, ".tmp", dir)
        try {
            temp.writeText(meta.toString(), Charsets.UTF_8)
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } finally {
            temp.delete()
        }
        addIndexedBytesLocked(dir.name, target.length() - before)
    }

    private fun appendLine(dir: File, line: JSONObject) {
        ensureIndexLocked()
        val text = line.toString() + "\n"
        val file = File(dir, STEPS_FILE)
        val before = file.takeIf { it.isFile }?.length() ?: 0L
        try {
            file.appendText(text, Charsets.UTF_8)
        } finally {
            // 按实际落盘长度增量记账：部分写失败时索引也不漂移。
            val after = file.takeIf { it.isFile }?.length() ?: before
            addIndexedBytesLocked(dir.name, after - before)
        }
    }

    private fun writeScreenshot(dir: File, name: String, jpegBase64: String): String {
        val bytes = decodeBase64(jpegBase64) ?: return ""
        ensureIndexLocked()
        val target = File(dir, name)
        val before = target.takeIf { it.isFile }?.length() ?: 0L
        val temp = File.createTempFile(STEP_PREFIX, ".tmp", dir)
        try {
            temp.writeBytes(bytes)
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } finally {
            temp.delete()
        }
        addIndexedBytesLocked(dir.name, bytes.size.toLong() - before)
        return name
    }

    private fun decodeBase64(value: String): ByteArray? = try {
        Base64.getDecoder().decode(value)
    } catch (_: IllegalArgumentException) {
        null
    }

    companion object {
        const val DIRECTORY = "runtime_logs"
        const val META_FILE = "task.json"
        const val STEPS_FILE = "steps.jsonl"
        const val STEP_PREFIX = "step_"
        const val STEP_SUFFIX = ".jpg"
        const val KIND_TASK_START = "task_start"
        const val KIND_STEP = "step"
        const val KIND_BLOCKED = "blocked"
        const val KIND_TASK_END = "task_end"
        const val STATUS_RUNNING = "running"
        const val STATUS_UNKNOWN = "unknown"
        private const val STATUS_FAILED = "failed"
        const val MB = 1024L * 1024L
        private const val TAG = "ObotRuntimeLog"

        fun stepFileName(step: Int): String = stepFileName(step, 1)

        fun stepFileName(step: Int, attempt: Int): String =
            if (attempt <= 1) {
                "%s%04d%s".format(STEP_PREFIX, step, STEP_SUFFIX)
            } else {
                "%s%04d_%d%s".format(STEP_PREFIX, step, attempt, STEP_SUFFIX)
            }

        fun stepNumberOf(name: String): Int =
            name.removePrefix(STEP_PREFIX).removeSuffix(STEP_SUFFIX).substringBefore('_').toIntOrNull() ?: -1

        fun stepAttemptOf(name: String): Int =
            name.removePrefix(STEP_PREFIX).removeSuffix(STEP_SUFFIX).substringAfter('_', "1").toIntOrNull() ?: 1

        fun formatBytes(bytes: Long): String = when {
            bytes >= MB -> String.format(java.util.Locale.US, "%.1f MB", bytes.toDouble() / MB)
            bytes >= 1024L -> String.format(java.util.Locale.US, "%.1f KB", bytes.toDouble() / 1024L)
            else -> "$bytes B"
        }
    }
}

private fun defaultRuntimeLogExecutor(): Executor =
    Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "obot-runtime-log").apply { isDaemon = true }
    }

/** 纯文件系统配额与滚动淘汰，供 JVM 单测精确验证。 */
internal object RuntimeLogRetention {
    fun enforce(root: File, quotaBytes: Long, activeTaskId: String?): RuntimeLogEnforcement {
        var total = totalBytes(root)
        if (total <= quotaBytes) return RuntimeLogEnforcement(total, emptyList(), emptyList())

        val removed = mutableListOf<String>()
        val trimmed = mutableListOf<String>()
        root.listFiles { file -> file.isDirectory }
            ?.map { it to startedAt(it) }
            ?.sortedBy { it.second }
            ?.forEach { (dir, _) ->
                if (total > quotaBytes && dir.name != activeTaskId) {
                    val size = dirSize(dir)
                    if (dir.deleteRecursively()) {
                        total -= size
                        removed += dir.name
                    }
                }
            }

        if (total <= quotaBytes) return RuntimeLogEnforcement(total, removed, trimmed)

        val activeDir = activeTaskId?.let { File(root, it) }?.takeIf { it.isDirectory }
            ?: return RuntimeLogEnforcement(total, removed, trimmed)

        total = trimActiveTask(activeDir, total, quotaBytes, trimmed)
        return RuntimeLogEnforcement(total, removed, trimmed)
    }

    private fun trimActiveTask(
        activeDir: File,
        initialTotal: Long,
        quotaBytes: Long,
        trimmed: MutableList<String>,
    ): Long {
        val logFile = File(activeDir, RuntimeLogStore.STEPS_FILE)
        val keptLines = if (logFile.isFile) {
            runCatching { logFile.readLines() }.getOrDefault(emptyList()).toMutableList()
        } else {
            mutableListOf()
        }
        val lineCountBefore = keptLines.size
        var total = evictPairedSteps(activeDir, keptLines, initialTotal, quotaBytes, trimmed)
        total = removeOrphanStepLines(activeDir, keptLines, total)
        total = dropOldestLogLines(keptLines, total, quotaBytes, trimmed)
        if (keptLines.size != lineCountBefore && logFile.isFile) {
            logFile.writeText(
                if (keptLines.isEmpty()) "" else keptLines.joinToString("\n", postfix = "\n"),
                Charsets.UTF_8,
            )
        }
        return total
    }

    // 单任务裁剪按步成对淘汰：截图与其 steps.jsonl 行同删，避免失效引用与步数不一致。
    private fun evictPairedSteps(
        activeDir: File,
        keptLines: MutableList<String>,
        initialTotal: Long,
        quotaBytes: Long,
        trimmed: MutableList<String>,
    ): Long {
        var total = initialTotal
        val stepFiles = activeDir.listFiles { file ->
            file.isFile && file.name.startsWith(RuntimeLogStore.STEP_PREFIX) && file.name.endsWith(RuntimeLogStore.STEP_SUFFIX)
        }?.sortedWith(
            compareBy(
                { RuntimeLogStore.stepNumberOf(it.name) },
                { RuntimeLogStore.stepAttemptOf(it.name) },
                { it.name },
            ),
        ).orEmpty()
        for (file in stepFiles) {
            if (total <= quotaBytes) break
            val size = file.length()
            val lineIndex = keptLines.indexOfFirst { line -> isPairedStepLine(line, file.name) }
            val lineBytes = if (lineIndex >= 0) {
                (keptLines[lineIndex] + "\n").toByteArray(Charsets.UTF_8).size.toLong()
            } else {
                0L
            }
            if (file.delete()) {
                total -= size + lineBytes
                trimmed += file.name
                if (lineIndex >= 0) keptLines.removeAt(lineIndex)
            }
        }
        return total
    }

    // 清除指向已不存在截图的孤儿行；无截图引用的行保留。
    private fun removeOrphanStepLines(activeDir: File, keptLines: MutableList<String>, initialTotal: Long): Long {
        var total = initialTotal
        val orphanIterator = keptLines.listIterator()
        while (orphanIterator.hasNext()) {
            val line = orphanIterator.next()
            val screenshot = pairedScreenshotOf(line)
            if (screenshot != null && !File(activeDir, screenshot).isFile) {
                total -= (line + "\n").toByteArray(Charsets.UTF_8).size.toLong()
                orphanIterator.remove()
            }
        }
        return total
    }

    private fun dropOldestLogLines(
        keptLines: MutableList<String>,
        initialTotal: Long,
        quotaBytes: Long,
        trimmed: MutableList<String>,
    ): Long {
        var total = initialTotal
        var drop = 0
        while (drop < keptLines.size && total > quotaBytes) {
            total -= (keptLines[drop] + "\n").toByteArray(Charsets.UTF_8).size.toLong()
            drop++
        }
        if (drop > 0) {
            keptLines.subList(0, drop).clear()
            trimmed += "${RuntimeLogStore.STEPS_FILE}#$drop"
        }
        return total
    }

    private fun isPairedStepLine(line: String, screenshotName: String): Boolean = runCatching {
        val obj = JSONObject(line)
        val kind = obj.optString("kind")
        if (kind != RuntimeLogStore.KIND_STEP && kind != RuntimeLogStore.KIND_BLOCKED) {
            false
        } else {
            val screenshot = obj.optString("screenshot")
            screenshot == screenshotName ||
                (screenshot.isBlank() && obj.optInt("step", -1) == RuntimeLogStore.stepNumberOf(screenshotName))
        }
    }.getOrDefault(false)

    private fun pairedScreenshotOf(line: String): String? = runCatching {
        val obj = JSONObject(line)
        val kind = obj.optString("kind")
        val screenshot = obj.optString("screenshot")
        if ((kind == RuntimeLogStore.KIND_STEP || kind == RuntimeLogStore.KIND_BLOCKED) && screenshot.isNotBlank()) {
            screenshot
        } else {
            null
        }
    }.getOrNull()

    fun totalBytes(root: File): Long {
        if (!root.exists()) return 0L
        if (root.isFile) return root.length()
        var sum = 0L
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val children = dir.listFiles() ?: continue
            children.forEach { child ->
                if (child.isDirectory) stack.addLast(child) else sum += child.length()
            }
        }
        return sum
    }

    fun dirSize(dir: File): Long = totalBytes(dir)

    private fun startedAt(dir: File): Long {
        val meta = File(dir, RuntimeLogStore.META_FILE).takeIf { it.isFile } ?: return dir.lastModified()
        return runCatching { JSONObject(meta.readText(Charsets.UTF_8)).optLong("started_at_ms", dir.lastModified()) }
            .getOrDefault(dir.lastModified())
    }
}

/** 把运行期观察/决策/回执接入端侧文件留存。 */
internal class RuntimeLogSinkAdapter(
    private val store: RuntimeLogStore,
    private val config: () -> AgentConfig,
) : RuntimeLogSink {
    private var taskModel: String = ""
    private var taskBaseUrl: String = ""

    override fun start(goal: String, startedAtMs: Long): String {
        val profile = config().activeVlmProfile()
        taskModel = profile?.model.orEmpty()
        taskBaseUrl = profile?.baseUrl.orEmpty()
        return store.beginTask(
            goal = goal,
            model = taskModel,
            baseUrl = taskBaseUrl,
            startedAtMs = startedAtMs,
        )
    }

    override fun step(
        taskId: String,
        step: Int,
        frame: AgentFrame,
        observation: ObservationView,
        decision: Decision,
        previous: RuntimeStepSnapshot?,
        tools: Set<HarnessTool>,
    ) {
        store.appendStep(
            taskId = taskId,
            step = step,
            frame = frame,
            observation = observation,
            decision = decision,
            previous = previous,
            tools = tools,
            model = taskModel,
            baseUrl = taskBaseUrl,
        )
    }

    override fun blocked(
        taskId: String,
        step: Int,
        kind: String,
        reason: String,
        snapshot: UiSnapshot?,
        frame: AgentFrame?,
    ) {
        store.appendBlocked(taskId, step, kind, reason, snapshot, frame)
    }

    override fun finish(taskId: String, result: RunResult, finalSnapshot: RuntimeStepSnapshot, endedAtMs: Long) {
        store.finishTask(taskId, result, finalSnapshot, endedAtMs)
    }

    override fun fail(taskId: String, error: Throwable, finalSnapshot: RuntimeStepSnapshot, endedAtMs: Long) {
        store.failTask(taskId, error, finalSnapshot, endedAtMs)
    }
}
