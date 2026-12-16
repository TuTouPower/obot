package com.obot.app.api

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.BlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 应用内置极简 HTTP/1.1 服务：只支持每个连接一次请求。
 * 「电脑控制」开启后局域网内零鉴权（不校验 `Authorization`，无头或任意头均放行），
 * 边界控制收敛为请求体上限、按来源固定窗口限流、单机执行互斥与不含请求体的 JSONL 审计；
 * 急停路由豁免入站限流。
 */
internal class OpenApiHttpServer(
    private val controller: OpenApiController,
    private val auditLog: ApiAuditLog,
    private val rateLimiter: ApiRateLimiter = ApiRateLimiter(),
    private val maxBodyBytes: Int = DEFAULT_MAX_BODY_BYTES,
    /** 备份导入有独立请求体上限：完整加密备份可达十余 MiB，普通端点仍受 64 KiB 约束。 */
    private val importMaxBodyBytes: Int = DEFAULT_MAX_IMPORT_BODY_BYTES,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val maxWorkers: Int = DEFAULT_MAX_WORKERS,
    private val maxQueuedConnections: Int = DEFAULT_MAX_QUEUED_CONNECTIONS,
    private val clientTimeoutMs: Int = DEFAULT_CLIENT_TIMEOUT_MS,
    private val serverSocketProvider: () -> ServerSocket = { ServerSocket() },
) {
    private val running = AtomicBoolean(false)
    private val lock = Any()
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    private var acceptThread: Thread? = null

    /** 在途连接登记：stop() 时逐个关闭以打断阻塞读并触发上传残留清理（t0156 f0002）。 */
    private val activeSockets: MutableSet<Socket> = java.util.Collections.synchronizedSet(mutableSetOf())

    @Volatile
    var boundPort: Int = 0
        private set

    /** 有界队列满时被拒绝的入站连接数，用于观测过载与测试断言。 */
    @Volatile
    var rejectedConnections: Int = 0
        private set

    fun isRunning(): Boolean = running.get()

    fun start(port: Int, bindAddress: String = "0.0.0.0", reservedSocket: ServerSocket? = null): Boolean {
        synchronized(lock) {
            if (running.get()) return true
            return try {
                val socket = reservedSocket ?: serverSocketProvider().also { serverSocket = it }
                serverSocket = socket
                if (reservedSocket == null) {
                    socket.reuseAddress = true
                    socket.bind(InetSocketAddress(InetAddress.getByName(bindAddress), port), DEFAULT_BACKLOG)
                }
                socket.soTimeout = ACCEPT_TIMEOUT_MS
                val pool = buildWorkerPool()
                executor = pool
                boundPort = socket.localPort
                running.set(true)
                val thread = Thread({ acceptLoop(socket, pool) }, "obot-open-api-accept").apply { isDaemon = true }
                acceptThread = thread
                thread.start()
                true
            } catch (_: IOException) {
                closeSocket()
                false
            } catch (_: SecurityException) {
                closeSocket()
                false
            }
        }
    }

    fun stop() {
        val threadToJoin: Thread?
        synchronized(lock) {
            running.set(false)
            threadToJoin = acceptThread
            acceptThread = null
            closeSocket()
            closeActiveSockets()
            executor?.shutdownNow()
            executor = null
            // 关池后二次快照：关池间隙内已被 accept 并登记的连接一并关闭并清登记（t0156 f0009）。
            closeActiveSockets(clear = true)
            boundPort = 0
        }
        // 等待 acceptLoop 退出 NioSocketImpl.accept() 并完成底层 fd 关闭，
        // 避免 Linux 下 stop() 返回瞬时内核 listen fd 尚未关闭。
        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            runCatching { threadToJoin.join(2_000) }
        }
    }

    private fun closeActiveSockets(clear: Boolean = false) {
        val snapshot = synchronized(activeSockets) { activeSockets.toList() }
        snapshot.forEach { socket -> runCatching { socket.close() } }
        if (clear) synchronized(activeSockets) { activeSockets.clear() }
    }

    private fun closeSocket() {
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    /**
     * 有界工作池：worker 数固定，等待队列有上限；队列满即拒绝而不是无限入队，
     * 避免未认证连接耗尽内存与 fd（`maxQueuedConnections=0` 时退化为直接交接）。
     */
    private fun buildWorkerPool(): ExecutorService {
        val queue: BlockingQueue<Runnable> = if (maxQueuedConnections <= 0) {
            SynchronousQueue()
        } else {
            ArrayBlockingQueue(maxQueuedConnections)
        }
        return ThreadPoolExecutor(
            maxWorkers.coerceAtLeast(1),
            maxWorkers.coerceAtLeast(1),
            0L,
            TimeUnit.MILLISECONDS,
            queue,
            { runnable -> Thread(runnable, "obot-open-api").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy(),
        )
    }

    private fun acceptLoop(socket: ServerSocket, pool: ExecutorService) {
        var consecutiveFailures = 0
        while (running.get()) {
            val client = try {
                socket.accept().also { consecutiveFailures = 0 }
            } catch (_: SocketTimeoutException) {
                // 监听 socket 的空闲 accept 超时是正常心跳（证明监听可用）：清零连续失败计数，
                // 跨时段的瞬时故障不得累计成永久停监听。
                consecutiveFailures = 0
                continue
            } catch (_: IOException) {
                // 主动 stop() 关闭监听 socket 时 running 已为 false，直接退出。
                if (!running.get()) break
                consecutiveFailures++
                if (consecutiveFailures >= MAX_ACCEPT_FAILURES_BEFORE_STOP) break
                if (!pauseAfterAcceptFailure()) break
                continue
            }
            // 立刻设置读超时：连接排队期间同样受超时约束，静默客户端不会长期占用 fd。
            // accept 时即登记在途集合，stop() 关闭快照须覆盖尚未进入 serve 的排队连接（t0156 f0008）。
            activeSockets.add(client)
            runCatching { client.soTimeout = clientTimeoutMs }
            try {
                pool.execute { serve(client) }
            } catch (_: RejectedExecutionException) {
                rejectedConnections++
                activeSockets.remove(client)
                rejectOverloaded(client)
            } catch (_: Exception) {
                activeSockets.remove(client)
                runCatching { client.close() }
            }
        }
        // 非主动 stop 导致的退出必须如实反映监听状态，不能继续对外宣称 running。
        if (running.get()) markListenerStopped(socket)
    }

    private fun pauseAfterAcceptFailure(): Boolean = try {
        Thread.sleep(ACCEPT_FAILURE_BACKOFF_MS)
        true
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    private fun markListenerStopped(socket: ServerSocket) {
        // 先在锁内清 boundPort 再置 running=false：观察到未监听时端口计数必然已归零，两个字段原子一致。
        synchronized(lock) {
            if (serverSocket === socket) {
                acceptThread = null
                closeSocket()
                executor?.shutdown()
                executor = null
                boundPort = 0
            }
        }
        running.set(false)
        android.util.Log.w(TAG, "开放 API 监听线程异常退出，已停止监听")
    }

    /** 队列已满：尽力回 503 后断开，绝不让新连接无限排队。 */
    private fun rejectOverloaded(client: Socket) {
        val startedAt = clockMs()
        val remote = client.inetAddress?.hostAddress.orEmpty()
        try {
            val body = OVERLOADED_BODY.toByteArray(Charsets.UTF_8)
            val header = buildString {
                append("HTTP/1.1 503 Service Unavailable\r\n")
                append("Content-Type: ").append(ApiHttpResponse.JSON_CONTENT_TYPE).append("\r\n")
                append("Content-Length: ").append(body.size).append("\r\n")
                append("Connection: close\r\n")
                append("Retry-After: 1\r\n")
                append("\r\n")
            }
            client.getOutputStream().run {
                write(header.toByteArray(Charsets.UTF_8))
                write(body)
                flush()
            }
        } catch (_: Exception) {
            // 对端已断开时直接关闭即可。
        } finally {
            runCatching { client.close() }
        }
        auditLog.append(
            remoteAddress = remote,
            method = "",
            path = "",
            status = 503,
            requestBytes = 0,
            elapsedMs = (clockMs() - startedAt).coerceAtLeast(0L),
        )
    }

    private fun serve(client: Socket) {
        val startedAt = clockMs()
        var method = ""
        var path = ""
        var requestBytes = 0
        var afterSend: (() -> Unit)? = null
        var response: ApiHttpResponse = ApiHttpResponse.error(400, "请求解析失败")
        try {
            client.soTimeout = clientTimeoutMs
            val input = BufferedInputStream(client.getInputStream())
            val output = BufferedOutputStream(client.getOutputStream())
            val requestLine = readLine(input, MAX_REQUEST_LINE_BYTES)
            if (requestLine == null) {
                response = ApiHttpResponse.error(400, "空请求")
            } else {
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    response = ApiHttpResponse.error(400, "请求行无效")
                } else {
                    method = parts[0].uppercase()
                    val rawTarget = parts[1]
                    path = rawTarget.substringBefore('?')
                    val headers = readHeaders(input)
                    val inboundFailure = inboundGuard(method, path, client.inetAddress?.hostAddress.orEmpty())
                    if (inboundFailure != null) {
                        response = inboundFailure
                    } else {
                        val rawContentLength = headers["content-length"]
                        val parsedContentLength = rawContentLength?.toLongOrNull()
                        val contentLength = (parsedContentLength ?: 0L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                        requestBytes = contentLength
                        // t0151/t0156：媒体与文件上传走流式直写（声明长度先行按路由上限拒绝，不整包读入堆）。
                        val isMediaUpload = method == "POST" && path == MEDIA_PATH
                        val isFileUpload = method == "POST" && path == FILES_PATH
                        val isStreamingUpload = isMediaUpload || isFileUpload
                        if (isFileUpload) {
                            // 仅文件上传放宽单次读超时（运行时空闲/总时限在拷贝循环执法）；媒体保持既有读超时（t0156 f0006）。
                            runCatching { client.soTimeout = maxOf(clientTimeoutMs, STREAMING_UPLOAD_SOCKET_TIMEOUT_MS) }
                        }
                        val bodyLimit = when {
                            path == BACKUP_IMPORT_PATH -> importMaxBodyBytes
                            isFileUpload -> FILE_MAX_BODY_BYTES
                            isMediaUpload -> MEDIA_MAX_BODY_BYTES
                            else -> maxBodyBytes
                        }
                        when {
                            headers["transfer-encoding"] != null -> response = ApiHttpResponse.error(400, "不支持分块请求体")
                            (rawContentLength != null && parsedContentLength == null) || (parsedContentLength != null && parsedContentLength < 0L) ->
                                response = ApiHttpResponse.error(400, "Content-Length 无效")
                            parsedContentLength != null && parsedContentLength > bodyLimit ->
                                response = ApiHttpResponse.error(413, "请求体超出上限")
                            isStreamingUpload -> {
                                val request = ApiHttpRequest(
                                    method = method,
                                    path = path,
                                    query = parseQuery(rawTarget.substringAfter('?', "")),
                                    headers = headers,
                                    body = ByteArray(0),
                                    remoteAddress = client.inetAddress?.hostAddress.orEmpty(),
                                    bodyStream = BoundedLengthInputStream(input, contentLength.toLong()),
                                    declaredBodyBytes = contentLength.toLong(),
                                )
                                response = controller.handle(request)
                                afterSend = response.afterSend
                            }
                            else -> {
                                val body = readBody(input, contentLength)
                                if (body == null) {
                                    response = ApiHttpResponse.error(400, "请求体读取不完整")
                                } else {
                                    val request = ApiHttpRequest(
                                        method = method,
                                        path = path,
                                        query = parseQuery(rawTarget.substringAfter('?', "")),
                                        headers = headers,
                                        body = body,
                                        remoteAddress = client.inetAddress?.hostAddress.orEmpty(),
                                    )
                                    response = controller.handle(request)
                                    afterSend = response.afterSend
                                }
                            }
                        }
                    }
                }
            }
            writeResponse(output, response)
        } catch (_: Exception) {
            response = ApiHttpResponse.error(400, "连接处理失败")
        } finally {
            activeSockets.remove(client)
            runCatching { client.close() }
            // 请求已提交的配置在本连接结束后生效，客户端中途断开也不跳过同步。
            afterSend?.let { action -> runCatching(action) }
            auditLog.append(
                remoteAddress = client.inetAddress?.hostAddress.orEmpty(),
                method = method,
                path = path,
                status = response.status,
                requestBytes = requestBytes,
                elapsedMs = (clockMs() - startedAt).coerceAtLeast(0L),
            )
        }
    }

    /**
     * 入站门禁：零鉴权下不再校验 `Authorization`，只保留按来源限流；
     * 急停路由豁免限流，确保配额耗尽时仍可立即停止。
     */
    private fun inboundGuard(method: String, path: String, remoteAddress: String): ApiHttpResponse? {
        if (ApiRateLimiter.isEmergencyStopPath(method, path)) return null
        if (!rateLimiter.allow(remoteAddress)) {
            return ApiHttpResponse.error(429, "请求过于频繁，请稍后重试")
        }
        return null
    }

    private fun readHeaders(input: BufferedInputStream): Map<String, String> {
        val headers = mutableMapOf<String, String>()
        var total = 0
        while (true) {
            val line = readLine(input, MAX_HEADER_LINE_BYTES) ?: break
            if (line.isEmpty()) break
            total += line.length
            if (total > MAX_HEADER_BYTES) break
            val index = line.indexOf(':')
            if (index <= 0) continue
            val name = line.substring(0, index).trim().lowercase()
            val value = line.substring(index + 1).trim()
            if (name.isNotEmpty()) headers[name] = value
        }
        return headers
    }

    private fun readBody(input: BufferedInputStream, length: Int): ByteArray? {
        if (length == 0) return ByteArray(0)
        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(body, offset, length - offset)
            if (read < 0) return null
            offset += read
        }
        return body
    }

    private fun readLine(input: BufferedInputStream, limit: Int): String? {
        val out = ByteArrayOutputStream()
        while (out.size() <= limit) {
            val value = input.read()
            if (value < 0) return if (out.size() == 0) null else out.toString(Charsets.UTF_8.name())
            if (value == '\n'.code) {
                val bytes = out.toByteArray()
                val end = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, end, Charsets.UTF_8)
            }
            out.write(value)
        }
        return null
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        return raw.split('&').mapNotNull { pair ->
            if (pair.isEmpty()) return@mapNotNull null
            val key = pair.substringBefore('=').trim()
            if (key.isEmpty()) return@mapNotNull null
            val value = java.net.URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
            key to value
        }.toMap()
    }

    private fun writeResponse(output: BufferedOutputStream, response: ApiHttpResponse) {
        val stream = response.stream
        if (stream != null) {
            val header = buildString {
                append("HTTP/1.1 ").append(response.status).append(' ').append(response.reason()).append("\r\n")
                append("Content-Type: ").append(response.contentType).append("\r\n")
                if (response.streamSize >= 0) append("Content-Length: ").append(response.streamSize).append("\r\n")
                append("Connection: close\r\n")
                append("Cache-Control: no-store\r\n")
                append("X-Content-Type-Options: nosniff\r\n")
                append("\r\n")
            }
            output.write(header.toByteArray(Charsets.UTF_8))
            stream.use { input ->
                val buffer = ByteArray(8 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                }
            }
            output.flush()
            return
        }
        val body = response.bytes ?: response.json?.toString()?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val header = buildString {
            append("HTTP/1.1 ").append(response.status).append(' ').append(response.reason()).append("\r\n")
            append("Content-Type: ").append(response.contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("\r\n")
        }
        output.write(header.toByteArray(Charsets.UTF_8))
        output.write(body)
        output.flush()
    }

    companion object {
        fun reservePort(port: Int): ServerSocket {
            val socket = ServerSocket()
            try {
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(port), DEFAULT_BACKLOG)
                return socket
            } catch (error: Exception) {
                runCatching { socket.close() }
                throw error
            }
        }
        const val DEFAULT_MAX_BODY_BYTES = 64 * 1024
        const val DEFAULT_MAX_IMPORT_BODY_BYTES = 16 * 1024 * 1024 + 64 * 1024
        const val MEDIA_MAX_BODY_BYTES = 50 * 1024 * 1024
        const val FILE_MAX_BODY_BYTES = 256 * 1024 * 1024
        // 与宿主 FILE_IDLE_TIMEOUT_MS 对齐：纯停顿由 socket 读超时在 ~15s 打断并归类 IDLE/TOTAL，不再容忍到 30s（t0156 f0007）。
        const val STREAMING_UPLOAD_SOCKET_TIMEOUT_MS = 15_000
        const val BACKUP_IMPORT_PATH = "/v1/backup/import"
        const val MEDIA_PATH = "/v1/media"
        const val FILES_PATH = "/v1/files"
        const val DEFAULT_MAX_WORKERS = 4
        const val DEFAULT_MAX_QUEUED_CONNECTIONS = 8
        const val DEFAULT_CLIENT_TIMEOUT_MS = 5_000
        private const val DEFAULT_BACKLOG = 16
        private const val MAX_REQUEST_LINE_BYTES = 8 * 1024
        private const val MAX_HEADER_LINE_BYTES = 8 * 1024
        private const val MAX_HEADER_BYTES = 32 * 1024
        private const val ACCEPT_TIMEOUT_MS = 1_000
        private const val ACCEPT_FAILURE_BACKOFF_MS = 100L
        private const val MAX_ACCEPT_FAILURES_BEFORE_STOP = 3
        private const val OVERLOADED_BODY = "{\"ok\":false,\"error\":\"开放 API 连接数已达上限，请稍后重试\"}"
        private const val TAG = "ObotOpenApi"
    }
}

/** 至多透传声明长度的字节流；媒体上传消费方据此流式拷贝，超声明字节不由本服务继续透传。 */
private class BoundedLengthInputStream(
    private val delegate: java.io.InputStream,
    private var remaining: Long,
) : java.io.InputStream() {
    override fun read(): Int {
        if (remaining <= 0) return -1
        val value = delegate.read()
        if (value >= 0) remaining--
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (remaining <= 0) return -1
        val allowed = minOf(length.toLong(), remaining).toInt()
        val read = delegate.read(buffer, offset, allowed)
        if (read > 0) remaining -= read
        return read
    }
}

/** 端口监听生命周期：电脑控制关闭时绝不占用端口。 */
internal class OpenApiServerManager(
    private val auditLog: (() -> ApiAuditLog?)? = null,
) {
    private val lock = Any()
    private var server: OpenApiHttpServer? = null
    private var activePort: Int = 0

    fun isRunning(): Boolean = synchronized(lock) { server?.isRunning() == true }

    fun boundPort(): Int = synchronized(lock) { server?.boundPort ?: 0 }

    fun apply(
        enabled: Boolean,
        port: Int,
        controller: OpenApiController?,
        auditRoot: java.io.File?,
        reservedSocket: ServerSocket? = null,
    ): Boolean = synchronized(lock) {
        val existing = server
        if (!enabled) {
            reservedSocket?.close()
            existing?.stop()
            server = null
            activePort = 0
            return true
        }
        if (controller == null) {
            reservedSocket?.close()
            return false
        }
        if (existing != null && existing.isRunning() && activePort == port) {
            reservedSocket?.close()
            return true
        }
        val created = OpenApiHttpServer(
            controller = controller,
            auditLog = auditLog?.invoke() ?: ApiAuditLog(auditRoot),
        )
        val started = created.start(port, reservedSocket = reservedSocket)
        if (started) {
            server = created
            activePort = port
            existing?.stop()
        }
        started
    }

    fun stop() = synchronized(lock) {
        server?.stop()
        server = null
        activePort = 0
    }
}
