package com.obot.app.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class BleOtaTest {

    private fun makeEsp32S3Binary(
        size: Int = 2048,
        magic: Byte = 0xE9.toByte(),
        segments: Byte = 6,
        chipId: Short = 0x0009,
        appDescMagic: Int = 0xABCD5432.toInt(),
        version: String? = "0.4.1",
    ): ByteArray {
        val bytes = ByteArray(size) { 0x5A }
        bytes[0] = magic
        bytes[1] = segments
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(12, chipId)
            putInt(32, appDescMagic)
        }
        if (version != null && size > 200) {
            val meta = "OBOT_FW_META:ver=$version;profile=voice_16m;".toByteArray(Charsets.UTF_8)
            System.arraycopy(meta, 0, bytes, 160, meta.size)
        }
        return bytes
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class FakeOtaTransport(
        var beforeInfoJson: String =
            """{"version":"0.4.0","board_profile":"voice_16m","slot":"app0","next_slot":"app1","state":"valid","max_bytes":3145728,"rollback_possible":false,"rollback_detected":false,"last_invalid":null,"running_sha256":""}""",
        var afterInfoJson: String =
            """{"version":"0.4.1","board_profile":"voice_16m","slot":"app1","next_slot":"app0","state":"valid","max_bytes":3145728,"rollback_possible":true,"rollback_detected":false,"last_invalid":null,"running_sha256":""}""",
        var maxPayloadBytes: Int = 496,
        var windowBytes: Int = 960,
    ) : OtaTransport {
        val commands = mutableListOf<String>()
        val writtenChunks = mutableListOf<Pair<Int, ByteArray>>()
        val acks = java.util.concurrent.LinkedBlockingQueue<String>()
        var failChunkAtOffset: Int? = null
        var errorNotifyAtOffset: Int? = null
        var rejectBeginReply: String? = null
        var rejectEndReply: String? = null
        var reconnectSucceeds = true
        var reconnected = false

        override fun isConnected(): Boolean = true

        override fun maxChunkPayloadBytes(): Int = maxPayloadBytes

        private var expectedTotal = 0
        private var pendingInWindow = 0
        private var receivedTotal = 0

        override fun sendControl(command: String): String {
            commands.add(command)
            return when {
                command == "ota_info" -> if (reconnected) afterInfoJson else beforeInfoJson
                command.startsWith("ota_begin ") -> {
                    rejectBeginReply?.let { throw HidLinkException(it) }
                    expectedTotal = command.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
                    pendingInWindow = 0
                    receivedTotal = 0
                    """{"slot":"app1","chunk_max":$maxPayloadBytes,"window_bytes":$windowBytes}"""
                }
                command == "ota_end" -> {
                    rejectEndReply?.let { throw HidLinkException(it) }
                    """{"slot":"app1","reboot":true}"""
                }
                command == "ota_abort" -> "ok"
                else -> "ok"
            }
        }

        override fun writeDataChunk(packet: ByteArray, withResponse: Boolean) {
            val offset = ByteBuffer.wrap(packet, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
            val payload = packet.copyOfRange(4, packet.size)
            if (failChunkAtOffset != null && offset >= failChunkAtOffset!!) {
                throw HidLinkException("GATT 写入失败（断连）")
            }
            writtenChunks.add(offset to payload)
            receivedTotal = offset + payload.size
            pendingInWindow += payload.size
            if (errorNotifyAtOffset != null && receivedTotal >= errorNotifyAtOffset!!) {
                acks.offer("err ota offset mismatch")
            } else if (receivedTotal == expectedTotal || pendingInWindow >= windowBytes || withResponse) {
                pendingInWindow = 0
                acks.offer("ack $receivedTotal")
            }
        }

        override fun flushAck(expectedTotal: Int, windowAckExpected: Boolean, timeoutMs: Long): String {
            if (!windowAckExpected && pendingInWindow > 0) {
                pendingInWindow = 0
                acks.offer("ack $expectedTotal")
            }
            return acks.poll(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                ?: throw HidLinkException("OTA 确认超时")
        }

        override fun waitRebootAndReconnect(timeoutMs: Long): Boolean {
            if (!reconnectSucceeds) return false
            reconnected = true
            return true
        }
    }

    @Test
    fun `OtaImageValidator checks header chip id size and extracts SHA256 and version`() {
        val valid = makeEsp32S3Binary(2048, version = "0.4.2")
        val parsed = OtaImageValidator.validate("hid_bridge.ino.bin", ByteArrayInputStream(valid))
        assertEquals(2048, parsed.sizeBytes)
        assertEquals(sha256Hex(valid), parsed.sha256Hex)
        assertEquals("0.4.2", parsed.embeddedVersion)

        val badCases = listOf(
            "空文件" to ByteArray(0),
            "过小" to ByteArray(100),
            "魔数非法" to makeEsp32S3Binary(512, magic = 0x00),
            "非 ESP32-S3 芯片" to makeEsp32S3Binary(512, chipId = 0x0000),
            "缺少应用描述" to makeEsp32S3Binary(512, appDescMagic = 0x12345678),
        )
        for ((label, bytes) in badCases) {
            try {
                OtaImageValidator.validate("bad.bin", ByteArrayInputStream(bytes))
                fail("应拒绝非法固件：$label")
            } catch (_: OtaValidationException) {
            }
        }

        try {
            OtaImageValidator.validate("huge.bin", ByteArrayInputStream(valid), maxBytes = 1024)
            fail("超出分区上限应被拒绝")
        } catch (_: OtaValidationException) {
        }
    }

    @Test
    fun `BleOtaClient streams windowed chunks verifies end and confirms upgraded slot after reboot`() {
        val bin = makeEsp32S3Binary(2200, version = "0.4.1")
        val image = OtaImageValidator.validate("fw.bin", ByteArrayInputStream(bin))
        val transport = FakeOtaTransport(
            afterInfoJson = """{"version":"0.4.1","board_profile":"voice_16m","slot":"app1","next_slot":"app0","state":"valid","max_bytes":3145728,"rollback_possible":true,"rollback_detected":false,"last_invalid":null,"running_sha256":"${image.sha256Hex}"}"""
        )
        val progresses = mutableListOf<OtaTransferProgress>()
        val outcome = BleOtaClient(transport).upgrade(
            image = image,
            windowBytes = 960,
            useWriteWithoutResponse = true,
            onProgress = { progresses += it },
            isCancelled = { false },
        )
        assertTrue(outcome is OtaUpgradeOutcome.Succeeded)
        val ok = outcome as OtaUpgradeOutcome.Succeeded
        assertEquals("app0", ok.before.slot)
        assertEquals("app1", ok.after.slot)
        assertEquals("0.4.1", ok.after.version)
        assertEquals(bin.size, transport.writtenChunks.sumOf { it.second.size })
        val reassembled = java.io.ByteArrayOutputStream()
        var expectedOffset = 0
        for ((offset, payload) in transport.writtenChunks) {
            assertEquals(expectedOffset, offset)
            reassembled.write(payload)
            expectedOffset += payload.size
        }
        assertEquals(sha256Hex(bin), sha256Hex(reassembled.toByteArray()))
        assertTrue(progresses.any { it.phase == OtaPhase.TRANSFERRING && it.sentBytes == bin.size })
        assertTrue(progresses.any { it.phase == OtaPhase.REBOOTING })
    }

    @Test
    fun `BleOtaClient cancels cleanly and reports firmware error or automatic rollback`() {
        val bin = makeEsp32S3Binary(2048, version = "0.4.1")
        val image = OtaImageValidator.validate("fw.bin", ByteArrayInputStream(bin))

        val cancelFlag = AtomicBoolean(false)
        val cancelTransport = FakeOtaTransport(maxPayloadBytes = 400)
        val cancelled = BleOtaClient(cancelTransport).upgrade(
            image = image,
            windowBytes = 800,
            useWriteWithoutResponse = true,
            onProgress = { if (it.sentBytes >= 400) cancelFlag.set(true) },
            isCancelled = { cancelFlag.get() },
        )
        assertTrue(cancelled is OtaUpgradeOutcome.Cancelled)
        assertTrue("取消时必须通知固件 ota_abort", "ota_abort" in cancelTransport.commands)

        val errTransport = FakeOtaTransport(maxPayloadBytes = 400, windowBytes = 800).apply {
            errorNotifyAtOffset = 800
        }
        val failed = BleOtaClient(errTransport).upgrade(
            image = image,
            windowBytes = 800,
            useWriteWithoutResponse = true,
            onProgress = {},
            isCancelled = { false },
        )
        assertTrue(failed is OtaUpgradeOutcome.Failed)
        assertTrue((failed as OtaUpgradeOutcome.Failed).reason.contains("offset mismatch"))

        val rollbackTransport = FakeOtaTransport(
            afterInfoJson = """{"version":"0.4.0","board_profile":"voice_16m","slot":"app0","next_slot":"app1","state":"valid","max_bytes":3145728,"rollback_possible":false,"rollback_detected":true,"last_invalid":"app1","running_sha256":"old"}"""
        )
        val rolledBack = BleOtaClient(rollbackTransport).upgrade(
            image = image,
            windowBytes = 960,
            useWriteWithoutResponse = true,
            onProgress = {},
            isCancelled = { false },
        )
        assertTrue(rolledBack is OtaUpgradeOutcome.RolledBack)
        assertFalse((rolledBack as OtaUpgradeOutcome.RolledBack).reason.isBlank())
    }

    @Test
    fun `BleOtaClient waits out pending_verify self-test and catches secondary rollback reboot`() {
        val bin = makeEsp32S3Binary(2048, version = "0.4.2-bad")
        val image = OtaImageValidator.validate("fw_bad.bin", ByteArrayInputStream(bin))

        val infoResponses = ArrayDeque(
            listOf(
                """{"version":"0.4.1","board_profile":"voice_16m","slot":"app1","next_slot":"app0","state":"valid","max_bytes":3145728,"rollback_possible":false,"rollback_detected":false,"last_invalid":null,"running_sha256":"old"}""",
                """{"version":"0.4.2-bad","slot":"app0","next_slot":"app1","state":"pending_verify","max_bytes":3145728,"rollback_possible":true,"rollback_detected":false,"last_invalid":null,"running_sha256":"bad"}""",
                "RECONNECT_THROW",
                """{"version":"0.4.1","board_profile":"voice_16m","slot":"app1","next_slot":"app0","state":"valid","max_bytes":3145728,"rollback_possible":false,"rollback_detected":true,"last_invalid":"app0","running_sha256":"old"}""",
            )
        )
        var reconnectCalls = 0
        val transport = object : OtaTransport {
            override fun isConnected(): Boolean = true
            override fun maxChunkPayloadBytes(): Int = 496
            override fun sendControl(command: String): String = when {
                command == "ota_info" -> {
                    val next = infoResponses.removeFirst()
                    if (next == "RECONNECT_THROW") throw HidLinkException("link dropped")
                    next
                }
                command.startsWith("ota_begin ") -> """{"slot":"app0","chunk_max":496,"window_bytes":4096}"""
                command == "ota_end" -> """{"slot":"app0","reboot":true}"""
                else -> "ok"
            }
            override fun writeDataChunk(packet: ByteArray, withResponse: Boolean) = Unit
            override fun flushAck(expectedTotal: Int, windowAckExpected: Boolean, timeoutMs: Long): String = "ack $expectedTotal"
            override fun waitRebootAndReconnect(timeoutMs: Long): Boolean {
                reconnectCalls++
                return true
            }
        }
        val slept = mutableListOf<Long>()
        val outcome = BleOtaClient(transport, sleepMs = { slept.add(it) }).upgrade(
            image = image,
            windowBytes = 4096,
            useWriteWithoutResponse = true,
        )
        assertTrue(outcome is OtaUpgradeOutcome.RolledBack)
        assertEquals("app0", (outcome as OtaUpgradeOutcome.RolledBack).after.lastInvalidSlot)
        assertEquals(2, reconnectCalls)
        assertTrue(slept.isNotEmpty())
    }

    @Test
    fun `BleOtaClient handles precondition rejections transfer drops end rejections small MTU and reconnect timeout`() {
        val bin = makeEsp32S3Binary(1024, version = "0.4.1")
        val image = OtaImageValidator.validate("fw.bin", ByteArrayInputStream(bin))

        val pendingVerify = BleOtaClient(
            FakeOtaTransport(
                beforeInfoJson = """{"version":"0.4.0","board_profile":"voice_16m","slot":"app0","next_slot":"app1","state":"pending_verify","max_bytes":3145728,"rollback_possible":false,"rollback_detected":false,"last_invalid":null,"running_sha256":""}"""
            )
        ).upgrade(image)
        assertTrue(pendingVerify is OtaUpgradeOutcome.Failed)
        assertTrue((pendingVerify as OtaUpgradeOutcome.Failed).reason.contains("自检"))

        val oversized = BleOtaClient(
            FakeOtaTransport(
                beforeInfoJson = """{"version":"0.4.0","board_profile":"voice_16m","slot":"app0","next_slot":"app1","state":"valid","max_bytes":512,"rollback_possible":false,"rollback_detected":false,"last_invalid":null,"running_sha256":""}"""
            )
        ).upgrade(image)
        assertTrue(oversized is OtaUpgradeOutcome.Failed)
        assertTrue((oversized as OtaUpgradeOutcome.Failed).reason.contains("上限"))

        val smallMtuTransport = FakeOtaTransport(maxPayloadBytes = 16)
        val smallMtu = BleOtaClient(smallMtuTransport).upgrade(image)
        assertTrue(smallMtu is OtaUpgradeOutcome.Failed)
        assertTrue((smallMtu as OtaUpgradeOutcome.Failed).reason.contains("MTU"))
        assertTrue("ota_abort" in smallMtuTransport.commands)

        val rejectBegin = BleOtaClient(
            FakeOtaTransport().apply { rejectBeginReply = "固件拒绝指令: err ota already active" }
        ).upgrade(image)
        assertTrue(rejectBegin is OtaUpgradeOutcome.Failed)
        assertTrue((rejectBegin as OtaUpgradeOutcome.Failed).reason.contains("already active"))

        val dropMidChunk = BleOtaClient(
            FakeOtaTransport(maxPayloadBytes = 400).apply { failChunkAtOffset = 400 }
        ).upgrade(image)
        assertTrue(dropMidChunk is OtaUpgradeOutcome.Failed)
        assertTrue((dropMidChunk as OtaUpgradeOutcome.Failed).reason.contains("断连"))

        val rejectEnd = BleOtaClient(
            FakeOtaTransport().apply { rejectEndReply = "固件拒绝指令: err ota invalid image" }
        ).upgrade(image)
        assertTrue(rejectEnd is OtaUpgradeOutcome.Failed)
        assertTrue((rejectEnd as OtaUpgradeOutcome.Failed).reason.contains("invalid image"))

        val reconnectFail = BleOtaClient(
            FakeOtaTransport().apply { reconnectSucceeds = false }
        ).upgrade(image)
        assertTrue(reconnectFail is OtaUpgradeOutcome.Failed)
        assertTrue((reconnectFail as OtaUpgradeOutcome.Failed).reason.contains("回连超时"))
    }

    @Test
    fun `upgrade with expected profile rejects missing or mismatched board profile before ota_begin`() {
        val image = OtaImageValidator.validate(
            "firmware_voice_16m.bin",
            java.io.ByteArrayInputStream(makeEsp32S3Binary(2048, version = "0.4.1")),
        )
        assertEquals("voice_16m", image.embeddedProfile)

        val missing = FakeOtaTransport(
            beforeInfoJson = """{"version":"0.4.0","slot":"app0","next_slot":"app1","state":"valid","max_bytes":3145728,"rollback_possible":false,"rollback_detected":false,"last_invalid":null,"running_sha256":""}""",
        )
        val missingOutcome = BleOtaClient(missing).upgrade(
            image = image,
            expectedBoardProfile = "voice_16m",
        )
        assertTrue(missingOutcome is OtaUpgradeOutcome.Failed)
        assertTrue(
            (missingOutcome as OtaUpgradeOutcome.Failed).reason.contains("未上报合法板型画像"),
        )
        assertFalse(missing.commands.any { it.startsWith("ota_begin") })

        val mismatched = FakeOtaTransport(
            beforeInfoJson = """{"version":"0.4.0","board_profile":"generic_4m","slot":"app0","next_slot":"app1","state":"valid","max_bytes":3145728,"rollback_possible":false,"rollback_detected":false,"last_invalid":null,"running_sha256":""}""",
        )
        val mismatchOutcome = BleOtaClient(mismatched).upgrade(
            image = image,
            expectedBoardProfile = "voice_16m",
        )
        assertTrue(mismatchOutcome is OtaUpgradeOutcome.Failed)
        assertTrue(
            (mismatchOutcome as OtaUpgradeOutcome.Failed).reason.contains("不匹配"),
        )
        assertFalse(mismatched.commands.any { it.startsWith("ota_begin") })
    }

    @Test
    fun `upgrade with expected profile proceeds when board profile matches`() {
        val transport = FakeOtaTransport()
        val image = OtaImageValidator.validate(
            "firmware_voice_16m.bin",
            java.io.ByteArrayInputStream(makeEsp32S3Binary(2048, version = "0.4.1")),
        )
        val outcome = BleOtaClient(transport).upgrade(
            image = image,
            expectedBoardProfile = "voice_16m",
        )
        assertTrue(outcome is OtaUpgradeOutcome.Succeeded)
        assertTrue(transport.commands.any { it.startsWith("ota_begin") })
    }

}
