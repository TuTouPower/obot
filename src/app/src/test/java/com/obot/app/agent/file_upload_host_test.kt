package com.obot.app.agent

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/** t0156：文件流拷贝上限/时限与 MIME 消毒（宿主层）。 */
class FileUploadHostTest {

    private class SlowStream(
        private val chunks: List<ByteArray>,
        private val sleepMsBetweenReads: Long,
    ) : InputStream() {
        private var index = 0
        private var offset = 0

        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (index >= chunks.size) return -1
            if (offset == 0 && index > 0) Thread.sleep(sleepMsBetweenReads)
            val chunk = chunks[index]
            val n = minOf(len, chunk.size - offset)
            System.arraycopy(chunk, offset, buffer, off, n)
            offset += n
            if (offset >= chunk.size) {
                index++
                offset = 0
            }
            return n
        }

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n < 0) -1 else one[0].toInt() and 0xFF
        }
    }

    @Test
    fun `copyFileBounded writes within limit and rejects overflow`() {
        val out = ByteArrayOutputStream()
        val written = StandaloneAgentHost.copyFileBounded(
            ByteArrayInputStream(byteArrayOf(1, 2, 3)), out,
            maxBytes = 3, idleTimeoutMs = 1_000, totalTimeoutMs = 1_000,
        )
        assertEquals(3L, written)
        assertEquals(3, out.size())

        try {
            StandaloneAgentHost.copyFileBounded(
                ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)), ByteArrayOutputStream(),
                maxBytes = 3, idleTimeoutMs = 1_000, totalTimeoutMs = 1_000,
            )
            fail("超限应抛 TOO_LARGE")
        } catch (expected: IllegalStateException) {
            assertEquals("TOO_LARGE", expected.message)
        }
    }

    @Test
    fun `copyFileBounded aborts on idle gap but allows slow steady progress`() {
        val chunks = listOf(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3))
        try {
            StandaloneAgentHost.copyFileBounded(
                SlowStream(chunks, sleepMsBetweenReads = 60), ByteArrayOutputStream(),
                maxBytes = 100, idleTimeoutMs = 20, totalTimeoutMs = 5_000,
            )
            fail("空闲间隔超限应抛 IDLE_TIMEOUT")
        } catch (expected: IllegalStateException) {
            assertEquals("IDLE_TIMEOUT", expected.message)
        }

        val out = ByteArrayOutputStream()
        val written = StandaloneAgentHost.copyFileBounded(
            SlowStream(chunks, sleepMsBetweenReads = 5), out,
            maxBytes = 100, idleTimeoutMs = 500, totalTimeoutMs = 5_000,
        )
        assertEquals(3L, written)
    }

    @Test
    fun `copyFileBounded aborts when total transfer time exceeds limit`() {
        val chunks = (1..50).map { byteArrayOf(it.toByte()) }
        try {
            StandaloneAgentHost.copyFileBounded(
                SlowStream(chunks, sleepMsBetweenReads = 10), ByteArrayOutputStream(),
                maxBytes = 10_000, idleTimeoutMs = 500, totalTimeoutMs = 50,
            )
            fail("总时限应抛 TOTAL_TIMEOUT")
        } catch (expected: IllegalStateException) {
            assertEquals("TOTAL_TIMEOUT", expected.message)
        }
    }

    @Test
    fun `copyFileBounded streams sixty mib without retaining it`() {
        // 生成式输入流 + 丢弃式输出汇：60MiB 全程只有固定缓冲在飞（内容回读在真机 AC-0004 以同等规模实证）。
        val block = ByteArray(1024 * 1024) { (it % 251).toByte() }
        val generating = object : InputStream() {
            private var remaining = 60L * 1024 * 1024
            private var offset = 0

            override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) return -1
                val n = minOf(len.toLong(), remaining, (block.size - offset).toLong()).toInt()
                System.arraycopy(block, offset, buffer, off, n)
                offset += n
                if (offset >= block.size) offset = 0
                remaining -= n
                return n
            }

            override fun read(): Int {
                val one = ByteArray(1)
                val n = read(one, 0, 1)
                return if (n < 0) -1 else one[0].toInt() and 0xFF
            }
        }
        var sinkBytes = 0L
        val sink = object : java.io.OutputStream() {
            override fun write(b: Int) {
                sinkBytes++
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                sinkBytes += len
            }
        }
        val written = StandaloneAgentHost.copyFileBounded(
            generating, sink,
            maxBytes = 256L * 1024 * 1024, idleTimeoutMs = 5_000, totalTimeoutMs = 60_000,
        )
        assertEquals(60L * 1024 * 1024, written)
        assertEquals(written, sinkBytes)
    }

    private class TimeoutAfterFirstStream : InputStream() {
        private var reads = 0
        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            reads++
            if (reads == 1) {
                buffer[off] = 1
                return 1
            }
            throw java.net.SocketTimeoutException("simulated stall")
        }

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n < 0) -1 else one[0].toInt() and 0xFF
        }
    }

    @Test
    fun `socket stall timeout maps to idle or total by elapsed time`() {
        // 空闲归类：已流逝远小于总时限 -> IDLE_TIMEOUT
        val idleTimes = listOf(0L, 1_000_000L, 5_000_000L).iterator()
        try {
            StandaloneAgentHost.copyFileBounded(
                TimeoutAfterFirstStream(), ByteArrayOutputStream(),
                maxBytes = 100, idleTimeoutMs = 15_000, totalTimeoutMs = 600_000,
                nanoTime = { idleTimes.next() },
            )
            fail("socket 停顿应归类 IDLE_TIMEOUT")
        } catch (expected: IllegalStateException) {
            assertEquals("IDLE_TIMEOUT", expected.message)
        }

        // 总时限归类：抛错时总已流逝超过总时限 -> TOTAL_TIMEOUT
        val totalTimes = listOf(0L, 1_000_000L, 700_000_000_000L).iterator()
        try {
            StandaloneAgentHost.copyFileBounded(
                TimeoutAfterFirstStream(), ByteArrayOutputStream(),
                maxBytes = 100, idleTimeoutMs = 15_000, totalTimeoutMs = 600_000,
                nanoTime = { totalTimes.next() },
            )
            fail("socket 停顿应归类 TOTAL_TIMEOUT")
        } catch (expected: IllegalStateException) {
            assertEquals("TOTAL_TIMEOUT", expected.message)
        }
    }

    @Test
    fun `sanitizeFileMime falls back to octet stream for unknown types`() {
        assertEquals("application/pdf", StandaloneAgentHost.sanitizeFileMime("Application/PDF; charset=binary"))
        assertEquals("application/octet-stream", StandaloneAgentHost.sanitizeFileMime(null))
        assertEquals("application/octet-stream", StandaloneAgentHost.sanitizeFileMime(""))
        assertEquals("application/octet-stream", StandaloneAgentHost.sanitizeFileMime("not-a-mime"))
        assertEquals("application/zip", StandaloneAgentHost.sanitizeFileMime("application/zip"))
    }
}
