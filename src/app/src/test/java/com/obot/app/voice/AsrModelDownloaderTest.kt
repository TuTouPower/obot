package com.obot.app.voice

import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** t0176：模型固定 URL 下载的校验/取消/失败清理契约（本地裸 HTTP 服务喂字节）。 */
class AsrModelDownloaderTest {
    private lateinit var serverSocket: ServerSocket
    private lateinit var payload: ByteArray
    private lateinit var payloadSha: String
    private val progressValues = mutableListOf<Int>()

    @Before
    fun setUp() {
        payload = ByteArray(300_000) { (it % 251).toByte() }
        payloadSha = sha256(payload)
        serverSocket = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        Thread {
            while (!serverSocket.isClosed) {
                try {
                    val socket = serverSocket.accept()
                    Thread {
                        socket.use { s ->
                            val input = s.getInputStream()
                            val headerBytes = mutableListOf<Byte>()
                            var matched = 0
                            val terminator = byteArrayOf(13, 10, 13, 10)
                            while (true) {
                                val b = input.read()
                                if (b < 0) break
                                headerBytes += b.toByte()
                                matched = if (b.toByte() == terminator[matched]) matched + 1 else 0
                                if (matched == 4) break
                            }
                            val requestLine = headerBytes.toByteArray().decodeToString().lineSequence().firstOrNull().orEmpty()
                            val missing = "/missing" in requestLine
                            val out = s.getOutputStream()
                            if (missing) {
                                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            } else {
                                out.write("HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                out.write(payload)
                            }
                            out.flush()
                        }
                    }.start()
                } catch (_: Exception) {
                    break
                }
            }
        }.start()
    }

    @After
    fun tearDown() {
        serverSocket.close()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun url(path: String) = "http://127.0.0.1:${serverSocket.localPort}$path"

    private fun tempPart(): File = File.createTempFile("model", ".part").apply { deleteOnExit() }

    @Test
    fun downloadSuccessVerifiesShaAndReportsProgress() {
        val part = tempPart()
        AsrModelDownloader().downloadToPart(url("/model"), part, payloadSha, onProgress = { progressValues += it })
        assertTrue(part.isFile)
        assertEquals(payloadSha, sha256(part.readBytes()))
        assertTrue(progressValues.isNotEmpty())
        assertEquals(100, progressValues.last())
        assertTrue(progressValues.zipWithNext().all { (a, b) -> a <= b })
    }

    @Test
    fun checksumMismatchRejectedAndPartRemoved() {
        val part = tempPart()
        try {
            AsrModelDownloader().downloadToPart(url("/model"), part, "0".repeat(64))
            fail("expected checksum failure")
        } catch (error: AsrAssetException) {
            assertEquals(AsrError.ASSET_CHECKSUM, error.error)
        }
        assertFalse(part.exists())
    }

    @Test
    fun http404MapsToDownloadFailedAndPartRemoved() {
        val part = tempPart()
        try {
            AsrModelDownloader().downloadToPart(url("/missing"), part, payloadSha)
            fail("expected download failure")
        } catch (error: AsrAssetException) {
            assertEquals(AsrError.DOWNLOAD_FAILED, error.error)
        }
        assertFalse(part.exists())
    }

    @Test
    fun oversizeDeclaredLengthRejectedBeforeWrite() {
        val part = tempPart()
        try {
            AsrModelDownloader().downloadToPart(url("/model"), part, payloadSha, expectedBytes = 1000L)
            fail("expected size cap failure")
        } catch (error: AsrAssetException) {
            assertEquals(AsrError.DOWNLOAD_FAILED, error.error)
        }
        assertFalse(part.exists())
    }

    @Test
    fun totalDurationCapStopsSlowDownload() {
        val part = tempPart()
        var now = 0L
        try {
            AsrModelDownloader().downloadToPart(
                url = url("/model"),
                partFile = part,
                expectedSha256 = payloadSha,
                maxDurationMs = 100L,
                clock = { now },
                onProgress = { now += 200L },
            )
            fail("expected timeout failure")
        } catch (error: AsrAssetException) {
            assertEquals(AsrError.DOWNLOAD_FAILED, error.error)
        }
        assertFalse(part.exists())
    }

    @Test
    fun cancelStopsAndRemovesPart() {
        val part = tempPart()
        val cancelled = AtomicBoolean(false)
        try {
            AsrModelDownloader().downloadToPart(
                url = url("/model"),
                partFile = part,
                expectedSha256 = payloadSha,
                onProgress = { cancelled.set(true) },
                isCancelled = { cancelled.get() },
            )
            fail("expected cancellation")
        } catch (error: AsrAssetException) {
            assertEquals(AsrError.CANCELLED, error.error)
        }
        assertFalse(part.exists())
    }
}
