package com.obot.app.api

import java.io.File
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/**
 * 开放 API 审计：每个请求追加一行 JSONL，仅记录方法、路径、状态、来源、体积与耗时。
 * 绝不记录 Bearer Token、请求体、密码或模型密钥。超过 2 MiB 时轮转一次保留历史。
 */
internal class ApiAuditLog(
    private val root: File?,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    // 同一 audit.jsonl 可能被多个 ApiAuditLog 实例（请求审计 / 设置变更审计）写入，
    // 锁必须按文件共享，否则跨实例的追加与轮转会交错。
    private val lock: Any = root?.let { fileLocks.computeIfAbsent(it.absolutePath) { Any() } } ?: Any()

    fun append(
        remoteAddress: String,
        method: String,
        path: String,
        status: Int,
        requestBytes: Int,
        elapsedMs: Long,
        extra: JSONObject? = null,
    ) {
        val dir = root ?: return
        synchronized(lock) {
            runCatching {
                dir.mkdirs()
                val file = File(dir, FILE_NAME)
                if (file.isFile && file.length() > MAX_BYTES) {
                    val rotated = File(dir, "$FILE_NAME.1")
                    if (rotated.exists()) rotated.delete()
                    file.renameTo(rotated)
                }
                val entry = JSONObject()
                    .put("at", Instant.ofEpochMilli(clock()).toString())
                    .put("remote", remoteAddress)
                    .put("method", method)
                    .put("path", sanitizePath(path))
                    .put("status", status)
                    .put("bytes", requestBytes)
                    .put("elapsed_ms", elapsedMs)
                extra?.let { entry.put("extra", it) }
                file.appendText(entry.toString() + "\n", Charsets.UTF_8)
            }
        }
    }

    /**
     * 设置变更审计：记录来源与字段旧值→新值，不含请求体正文。
     * 零鉴权后这是追述「谁在何时改了什么」的唯一凭据。
     */
    fun appendSettingChange(
        field: String,
        oldValue: String,
        newValue: String,
        source: String,
        method: String = "PATCH",
    ) {
        append(
            remoteAddress = source,
            method = method.uppercase(),
            path = "/v1/settings",
            status = 200,
            requestBytes = 0,
            elapsedMs = 0,
            extra = JSONObject()
                .put("change", field)
                .put("old", oldValue)
                .put("new", newValue)
                .put("source", source),
        )
    }

    /**
     * 读取最近 [limit] 条审计记录（含轮转前的 `audit.jsonl.1`，按时间先后拼接后取尾部）。
     * 只回传既有审计字段，不含任何请求体正文；解析失败的损坏行直接跳过。
     */
    fun recent(limit: Int): JSONArray {
        val dir = root ?: return JSONArray()
        if (limit <= 0) return JSONArray()
        val recentLines = ArrayDeque<String>()
        synchronized(lock) {
            listOf(File(dir, "$FILE_NAME.1"), File(dir, FILE_NAME)).forEach { file ->
                if (file.isFile) runCatching {
                    file.useLines { lines ->
                        lines.filter { it.isNotBlank() }.forEach { line ->
                            if (recentLines.size == limit) recentLines.removeFirst()
                            recentLines.addLast(line)
                        }
                    }
                }
            }
        }
        return JSONArray().apply {
            recentLines.forEach { line -> runCatching { JSONObject(line) }.getOrNull()?.let(::put) }
        }
    }

    private fun sanitizePath(path: String): String =
        path.substringBefore('?').takeIf { it.startsWith("/") }?.take(MAX_PATH_CHARS) ?: "/invalid"

    companion object {
        const val DIRECTORY = "api_audit"
        const val FILE_NAME = "audit.jsonl"
        private const val MAX_BYTES = 2L * 1024 * 1024
        private const val MAX_PATH_CHARS = 512
        private val fileLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    }
}

/** 固定窗口限流：默认每来源每分钟 120 次，超限返回 429。 */
internal class ApiRateLimiter(
    private val maxRequests: Int = DEFAULT_MAX_REQUESTS,
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private data class Bucket(val windowStart: Long, var count: Int)

    private val lock = Any()
    private val buckets = mutableMapOf<String, Bucket>()

    fun allow(key: String): Boolean = synchronized(lock) {
        val now = clock()
        if (buckets.size > MAX_SOURCES) {
            buckets.entries.removeIf { now - it.value.windowStart > windowMs }
        }
        val bucket = buckets[key]
        if (bucket == null || now - bucket.windowStart >= windowMs) {
            buckets[key] = Bucket(now, 1)
            return true
        }
        if (bucket.count >= maxRequests) return false
        bucket.count += 1
        true
    }

    companion object {
        const val DEFAULT_MAX_REQUESTS = 120
        const val DEFAULT_WINDOW_MS = 60_000L
        private const val MAX_SOURCES = 2_048

        /**
         * 急停路由豁免入站限流：高频调用或已耗尽配额时 `POST /v1/tasks/stop`
         * 与 `POST /v1/tasks/{id}/stop` 必须永远可达。
         * 只豁免精确的 POST 急停路由与合法任务 id：`GET`（405）、未知 id（404）等
         * 不会执行停止的请求仍需受限流约束，避免零鉴权面出现无配额入口。
         */
        fun isEmergencyStopPath(method: String, path: String): Boolean {
            if (!method.equals("POST", ignoreCase = true)) return false
            val segments = path.trim('/').split('/').filter { it.isNotEmpty() }
            if (segments.size < 3 || segments[0] != "v1" || segments[1] != "tasks") return false
            return when (segments.size) {
                3 -> segments[2] == "stop"
                4 -> segments[3] == "stop" && TASK_ID_PATTERN.matches(segments[2])
                else -> false
            }
        }

        /** 任务 id 形态：字母数字开头，允许 `-`/`_`/`.`，长度 ≤128（`api-<uuid>` 等）。 */
        private val TASK_ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    }
}
