package com.obot.app.bridge

import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Bulk-transfer seam over the native USB CDC interface.
 *
 * Production uses [AndroidUsbSerialEndpoint]; JVM tests provide an in-memory
 * fake so the transport, framing and emergency path run without Robolectric USB.
 *
 * [open] must also perform the CDC class-level setup (line coding plus
 * SET_CONTROL_LINE_STATE with DTR|RTS): the ESP32-S3 Arduino core only enables
 * its CDC transmit queue once the host asserts DTR, so an endpoint that skips
 * that step receives no replies.
 */
interface UsbSerialEndpoint {
    val identity: PeripheralIdentity
    fun open(): Boolean
    fun write(bytes: ByteArray): Int
    /** Blocks up to [timeoutMs]; returns bytes read, or -1 on timeout. */
    fun read(buffer: ByteArray, timeoutMs: Int): Int
    /**
     * True while the device can still carry bytes. `read` returning -1 is also
     * the normal idle timeout, so the transport uses this to tell an idle link
     * from a vanished device.
     */
    fun isAttached(): Boolean = true
    fun close()
}

/**
 * `HidTransport` over the native USB CDC serial port.
 *
 * One reader thread cuts the byte stream into `<id> ok|err ...` lines and hands
 * each reply to the waiting request, so writes never have to poll for their own
 * answer. `writeEmergency` bypasses the command wait entirely: only the raw
 * bulk transfer is serialized, letting `reset` reach the firmware while a
 * gesture reply is still pending.
 */
class UsbCdcTransport(
    private val endpoint: UsbSerialEndpoint,
    private val replyTimeoutMs: Long = DEFAULT_REPLY_TIMEOUT_MS,
    private val readPollTimeoutMs: Int = DEFAULT_READ_POLL_MS,
) : HidTransport {
    @Volatile private var open = false
    @Volatile private var readerThread: Thread? = null
    private val writeLock = Any()
    private val lineLock = Any()
    private val line = StringBuilder()
    private val pending = ConcurrentHashMap<Int, LinkedBlockingQueue<String>>()
    private val disconnectNotified = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Invoked once from the reader thread when the link fails on its own. */
    @Volatile var onDisconnected: (() -> Unit)? = null

    fun connect(): Boolean {
        close()
        if (!endpoint.open()) return false
        synchronized(lineLock) { line.setLength(0) }
        pending.clear()
        disconnectNotified.set(false)
        open = true
        readerThread = thread(name = "obot-usb-cdc-reader", isDaemon = true) { readLoop() }
        return true
    }

    override fun state(): LinkState = if (open) LinkState.CONNECTED else LinkState.DISCONNECTED

    /** Mirrors the endpoint's device presence so the host can pick reattach over teardown. */
    fun isAttached(): Boolean = runCatching { endpoint.isAttached() }.getOrDefault(false)

    override fun peripheralIdentity(): PeripheralIdentity = endpoint.identity

    override fun write(line: String): String = writeCurrent(line) { true }

    override fun writeCurrent(line: String, isCurrent: () -> Boolean): String {
        if (!isCurrent()) throw HidLinkException("指令已由停止或断连取消")
        // `hello` (and its auth failure) are the only unnumbered exchanges.
        val slotKey = line.substringBefore(' ').toIntOrNull() ?: HANDSHAKE_SLOT
        val slot = LinkedBlockingQueue<String>(1)
        pending[slotKey] = slot
        try {
            writeFrame(line)
            val reply = slot.poll(replyTimeoutMs, TimeUnit.MILLISECONDS)
                ?: throw HidLinkException("USB 回复超时")
            if (reply.isEmpty()) throw HidLinkException("USB 链路已断开")
            return reply
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw HidLinkException("USB 指令被中断")
        } finally {
            pending.remove(slotKey)
        }
    }

    /**
     * Serialized raw write with no reply waiter: an emergency `reset` must not
     * block behind the reply timeout of an in-flight gesture.
     */
    override fun writeEmergency(line: String): String {
        writeFrame(line)
        return ""
    }

    internal fun pendingCount(): Int = pending.size

    private fun writeFrame(line: String) {
        val payload = (line + "\n").toByteArray(StandardCharsets.UTF_8)
        if (payload.size - 1 > HidProtocol.MAX_REQUEST_BYTES) {
            throw HidLinkException("USB 帧超过 ${HidProtocol.MAX_REQUEST_BYTES} 字节")
        }
        synchronized(writeLock) {
            if (!open) throw HidLinkException("USB 链路未连接")
            val written = try {
                endpoint.write(payload)
            } catch (error: Exception) {
                finish()
                throw HidLinkException("USB 写入失败: ${error.message}")
            }
            if (written != payload.size) {
                finish()
                throw HidLinkException("USB 写入不完整: $written/${payload.size}")
            }
        }
    }

    private fun readLoop() {
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var instantEmptyReads = 0
        while (open) {
            val startedAt = System.nanoTime()
            val count = try {
                endpoint.read(buffer, readPollTimeoutMs)
            } catch (_: Exception) {
                finish()
                return
            }
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
            if (!open) return
            if (count <= 0) {
                // -1 is also the normal idle timeout. Only a device that is gone
                // (or an endpoint returning instantly) means the link is dead.
                if (!runCatching { endpoint.isAttached() }.getOrDefault(false)) {
                    finish()
                    return
                }
                if (elapsedMs * 2L < readPollTimeoutMs) {
                    instantEmptyReads++
                    if (instantEmptyReads >= MAX_INSTANT_EMPTY_READS) {
                        finish()
                        return
                    }
                    runCatching { Thread.sleep(READ_BACKOFF_MS * instantEmptyReads) }
                } else {
                    instantEmptyReads = 0
                }
                continue
            }
            instantEmptyReads = 0
            appendAndDispatch(String(buffer, 0, count, StandardCharsets.UTF_8))
        }
    }

    /** Reassembles frames that a USB packet split or coalesced arbitrarily. */
    private fun appendAndDispatch(chunk: String) {
        synchronized(lineLock) {
            line.append(chunk)
            while (true) {
                val end = line.indexOf("\n")
                if (end < 0) break
                val frame = line.substring(0, end).trimEnd('\r')
                line.delete(0, end + 1)
                dispatch(frame)
            }
            // A host that never sends a newline must not grow memory without bound.
            if (line.length > MAX_UNDELIMITED_CHARS) line.setLength(0)
        }
    }

    private fun dispatch(frame: String) {
        if (frame.isEmpty()) return
        if (frame.startsWith("status ")) return
        if (frame.startsWith("warn ")) return
        val id = frame.substringBefore(' ').toIntOrNull()
        if (id != null) {
            pending[id]?.offer(frame)
            return
        }
        // Unnumbered replies (`ok hello` / `err auth`) belong to the handshake.
        pending[HANDSHAKE_SLOT]?.offer(frame)
    }

    /** Wakes every waiter and marks the link down. Safe to call repeatedly. */
    internal fun finish() {
        val wasOpen = open
        open = false
        synchronized(lineLock) { line.setLength(0) }
        pending.values.forEach { it.offer("") }
        pending.clear()
        if (wasOpen && disconnectNotified.compareAndSet(false, true)) {
            runCatching { onDisconnected?.invoke() }
        }
    }

    /**
     * Signal stop, then let the reader leave its in-flight `bulkTransfer` before
     * the connection is torn down. A read that honours the poll timeout exits
     * within [CLOSE_JOIN_MS]; only a truly stuck read is unblocked by closing
     * the device connection, so that fallback runs after the bounded join.
     */
    override fun close() {
        val wasOpen = open
        open = false
        val reader = readerThread
        readerThread = null
        if (reader != null && reader !== Thread.currentThread()) {
            runCatching { reader.join(CLOSE_JOIN_MS) }
            if (reader.isAlive) {
                // The reader is still inside a bulk transfer that ignored the
                // poll timeout; closing the connection is the only way to make
                // it return, so accept the overlap after the bounded wait.
                runCatching { endpoint.close() }
                runCatching { reader.join(CLOSE_FORCE_JOIN_MS) }
            }
        }
        runCatching { endpoint.close() }
        synchronized(lineLock) { line.setLength(0) }
        pending.values.forEach { it.offer("") }
        pending.clear()
        if (wasOpen) {
            // An explicit close is driven by the owner (hot switch or detach)
            // and must not re-enter the host state machine.
            disconnectNotified.set(true)
        }
    }

    companion object {
        const val DEFAULT_REPLY_TIMEOUT_MS = 8_000L
        const val DEFAULT_READ_POLL_MS = 200
        const val READ_BUFFER_BYTES = 4_096
        const val MAX_UNDELIMITED_CHARS = 4_096
        const val CLOSE_JOIN_MS = 600L
        /** Extra wait after force-closing a connection to unblock a stuck read. */
        const val CLOSE_FORCE_JOIN_MS = 200L
        /** Backoff for an endpoint that returns -1 without blocking (device gone). */
        const val READ_BACKOFF_MS = 50L
        /** Consecutive instant empty reads before the link is declared dead. */
        const val MAX_INSTANT_EMPTY_READS = 5
        /** Slot key for the unnumbered `hello` handshake exchange. */
        internal const val HANDSHAKE_SLOT = -1
    }
}
