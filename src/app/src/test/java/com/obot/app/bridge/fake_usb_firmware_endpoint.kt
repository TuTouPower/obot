package com.obot.app.bridge

import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

/** `status` JSON matching the unified firmware schema used by the phone parser. */
internal fun fakeHidStatusJson(
    mode: String = "usb_abs",
    transport: String = "usb_cdc",
    usb: String = "ok",
    ble: String = "unavailable",
): String = """{"up":1000,"heap":100000,"mode":"$mode","transport":"$transport","usb":"$usb",""" +
    """"ble":"$ble","ble_abs":true,"path_guard":true,"keyboard":false,"mic":"absent",""" +
    """"ble_paired":true,"pairing_window_open":false,"pairing_window_remaining_sec":0}"""

/**
 * In-memory ESP32-S3 `USBHID + USBCDC` composite: answers numbered commands on
 * the CDC bulk pair exactly like the firmware's line protocol.
 *
 * Chunks are handed out verbatim, so a test can split one reply across reads or
 * coalesce several replies into a single read.
 */
internal class FakeUsbFirmwareEndpoint(
    private val token: String = "tok",
    var mode: String = "usb_abs",
    var transportName: String = "usb_cdc",
    var autoReply: Boolean = true,
    private val openSucceeds: Boolean = true,
) : UsbSerialEndpoint {
    override val identity: PeripheralIdentity = PeripheralIdentity("usb:1:1", "obot USB")

    val writes = CopyOnWriteArrayList<String>()

    @Volatile var opened = false
        private set

    @Volatile var closed = false
        private set

    @Volatile var replyFilter: (String) -> Boolean = { true }

    /** When set, `write` reports this many bytes accepted to emulate a short bulk transfer. */
    @Volatile var writeBytesLimit: Int? = null

    /** Firmware session auth state; [resetAuth] emulates a bus-suspend `detach()`. */
    @Volatile var authenticated: Boolean = true

    /** Mirrors `UsbManager.deviceList` membership; [simulateRemoval] emulates an unplug. */
    @Volatile var attached: Boolean = true

    private val chunks = ArrayDeque<String>()
    private val inputLock: java.lang.Object = java.lang.Object()

    fun resetAuth() {
        authenticated = false
    }

    fun simulateRemoval() {
        attached = false
    }

    override fun isAttached(): Boolean = attached

    override fun open(): Boolean {
        if (!openSucceeds) return false
        opened = true
        closed = false
        return true
    }

    override fun write(bytes: ByteArray): Int {
        if (!opened) return -1
        val line = String(bytes, StandardCharsets.UTF_8).trimEnd('\n')
        writes.add(line)
        writeBytesLimit?.let { return minOf(it, bytes.size) }
        if (autoReply && replyFilter(line)) respond(line)
        return bytes.size
    }

    /**
     * Blocks up to [timeoutMs] like `UsbDeviceConnection.bulkTransfer`, returning
     * -1 only after the wait expires or the endpoint closes. A fake that returned
     * immediately would let a busy-spinning reader thread pass unnoticed.
     */
    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        val chunk = synchronized(inputLock) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (chunks.isEmpty()) {
                if (!opened) return -1
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) return -1
                try {
                    inputLock.wait(remaining)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return -1
                }
            }
            chunks.removeFirst()
        }
        val data = chunk.toByteArray(StandardCharsets.UTF_8)
        val count = minOf(buffer.size, data.size)
        System.arraycopy(data, 0, buffer, 0, count)
        if (count < data.size) pushChunk(chunk.substring(count))
        return count
    }

    override fun close() {
        synchronized(inputLock) {
            opened = false
            closed = true
            inputLock.notifyAll()
        }
    }

    fun pushChunk(chunk: String) {
        synchronized(inputLock) {
            chunks.addLast(chunk)
            inputLock.notifyAll()
        }
    }

    fun writesMatching(fragment: String): List<String> = writes.filter { it.contains(fragment) }

    private fun respond(line: String) {
        if (line.startsWith("hello")) {
            val ok = line.trim() == "hello"
            authenticated = ok
            pushChunk(if (ok) "ok hello\n" else "err auth\n")
            return
        }
        val id = line.substringBefore(' ').toIntOrNull() ?: return
        if (!authenticated) {
            // The firmware tags every reply to a numbered request, even an
            // auth rejection, so the client can route it and re-authenticate.
            pushChunk("$id err auth\n")
            return
        }
        val body = line.substringAfter(' ', "")
        when {
            body == "status" -> pushChunk("$id ok ${fakeHidStatusJson(mode, transportName)}\n")
            body == "wake_list" ->
                pushChunk("""$id ok {"active":"haixiaoou","words":["haixiaoou"]}""" + "\n")
            body == "ota_info" ->
                pushChunk("""$id ok {"version":"0.5.0","slot":"app0","state":"valid","rollback_detected":false}""" + "\n")
            else -> pushChunk("$id ok\n")
        }
    }
}
