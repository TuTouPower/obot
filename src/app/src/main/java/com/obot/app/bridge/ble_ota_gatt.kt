package com.obot.app.bridge

import org.json.JSONException
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * 外设蓝牙 OTA GATT 服务定义与无线升级协议客户端。
 * UUID 必须与 src/firmware/hid_bridge/ota_service.h 保持一致。
 */
object BleOtaGatt {
    val SERVICE_UUID: UUID = UUID.fromString("b2fe0000-5a1e-4c1f-9a20-3d0b1c2e4f01")
    val DATA_UUID: UUID = UUID.fromString("b2fe0001-5a1e-4c1f-9a20-3d0b1c2e4f01")
    val NOTIFY_UUID: UUID = UUID.fromString("b2fe0002-5a1e-4c1f-9a20-3d0b1c2e4f01")

    const val PACKET_HEADER_BYTES = 4
    const val MAX_CHUNK_PAYLOAD = 496
    const val DEFAULT_WINDOW_BYTES = 4096
    const val ACK_TIMEOUT_MS = 12_000L
    const val REBOOT_RECONNECT_TIMEOUT_MS = 30_000L
}

data class OtaFirmwareInfo(
    val version: String,
    val slot: String,
    val nextSlot: String,
    val state: String,
    val maxBytes: Int,
    val rollbackPossible: Boolean,
    val rollbackDetected: Boolean,
    val lastInvalidSlot: String?,
    val runningSha256: String,
    /** 外设上报板型画像（generic_4m/voice_16m）；旧固件不上报时为空串。 */
    val boardProfile: String = "",
)

enum class OtaPhase {
    PREPARING,
    TRANSFERRING,
    VERIFYING,
    REBOOTING,
    RECONNECTING,
    COMPLETED,
    ROLLED_BACK,
    CANCELLED,
    FAILED,
}

data class OtaTransferProgress(
    val phase: OtaPhase,
    val sentBytes: Int,
    val totalBytes: Int,
    val message: String,
)

sealed class OtaUpgradeOutcome {
    data class Succeeded(val before: OtaFirmwareInfo, val after: OtaFirmwareInfo) : OtaUpgradeOutcome()
    data class RolledBack(
        val before: OtaFirmwareInfo,
        val after: OtaFirmwareInfo,
        val reason: String,
    ) : OtaUpgradeOutcome()
    data class Failed(val reason: String) : OtaUpgradeOutcome()
    data object Cancelled : OtaUpgradeOutcome()
}

interface OtaTransport {
    fun isConnected(): Boolean
    fun maxChunkPayloadBytes(): Int
    fun sendControl(command: String): String
    fun writeDataChunk(packet: ByteArray, withResponse: Boolean)
    fun flushAck(expectedTotal: Int, windowAckExpected: Boolean, timeoutMs: Long): String
    fun waitRebootAndReconnect(timeoutMs: Long): Boolean
}

object OtaProtocolParser {
    fun parseInfo(rawJson: String): OtaFirmwareInfo {
        val json = parseObject(rawJson, "OTA 状态 JSON 非法")
        val version = json.optString("version", "").ifBlank {
            throw HidProtocolException("OTA 状态缺少 version")
        }
        val slot = json.optString("slot", "").ifBlank {
            throw HidProtocolException("OTA 状态缺少 slot")
        }
        val lastInvalid = if (json.isNull("last_invalid")) null else json.optString("last_invalid").takeIf { it.isNotBlank() }
        return OtaFirmwareInfo(
            version = version,
            slot = slot,
            nextSlot = json.optString("next_slot", ""),
            state = json.optString("state", "valid"),
            maxBytes = json.optInt("max_bytes", OtaImageValidator.DEFAULT_MAX_BYTES),
            rollbackPossible = json.optBoolean("rollback_possible", false),
            rollbackDetected = json.optBoolean("rollback_detected", false),
            lastInvalidSlot = lastInvalid,
            runningSha256 = json.optString("running_sha256", ""),
            boardProfile = json.optString("board_profile", "").trim(),
        )
    }

    fun parseBegin(rawJson: String): Pair<Int, Int> {
        val json = parseObject(rawJson, "OTA 起始回复 JSON 非法")
        val chunkMax = json.optInt("chunk_max", BleOtaGatt.MAX_CHUNK_PAYLOAD)
        val windowBytes = json.optInt("window_bytes", BleOtaGatt.DEFAULT_WINDOW_BYTES)
        return chunkMax to windowBytes
    }

    private fun parseObject(raw: String, message: String): JSONObject = try {
        JSONObject(raw)
    } catch (error: JSONException) {
        throw HidProtocolException("$message: ${error.message}")
    }
}

class BleOtaClient(
    private val transport: OtaTransport,
    private val sleepMs: (Long) -> Unit = { Thread.sleep(it) },
) {

    fun queryInfo(): OtaFirmwareInfo = OtaProtocolParser.parseInfo(transport.sendControl("ota_info"))

    fun upgrade(
        image: ValidatedOtaImage,
        windowBytes: Int = BleOtaGatt.DEFAULT_WINDOW_BYTES,
        useWriteWithoutResponse: Boolean = true,
        expectedBoardProfile: String? = null,
        onProgress: (OtaTransferProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): OtaUpgradeOutcome {
        val before = prepareUpgrade(image, expectedBoardProfile, onProgress).let { (info, error) ->
            if (error != null) return error
            info!!
        }
        val negotiated = runCatching {
            OtaProtocolParser.parseBegin(transport.sendControl("ota_begin ${image.sizeBytes} ${image.sha256Hex} $windowBytes"))
        }.getOrElse { return OtaUpgradeOutcome.Failed("外设拒绝开始升级：${it.message}") }

        val chunkSize = minOf(
            negotiated.first,
            transport.maxChunkPayloadBytes(),
            BleOtaGatt.MAX_CHUNK_PAYLOAD,
        )
        if (chunkSize < 24) {
            bestEffortAbort()
            return OtaUpgradeOutcome.Failed("蓝牙链路 MTU 过小（当前单块上限 $chunkSize 字节），请协商更大 MTU 后重试")
        }

        val transferOutcome = streamImageAndEnd(
            image = image,
            chunkSize = chunkSize,
            windowBytes = negotiated.second,
            useWriteWithoutResponse = useWriteWithoutResponse,
            onProgress = onProgress,
            isCancelled = isCancelled,
        )
        if (transferOutcome != null) return transferOutcome

        onProgress(OtaTransferProgress(OtaPhase.REBOOTING, image.sizeBytes, image.sizeBytes, "校验通过，外设正在切换分区并重启…"))
        onProgress(OtaTransferProgress(OtaPhase.RECONNECTING, image.sizeBytes, image.sizeBytes, "正在等待外设重启并自动回连…"))
        if (!transport.waitRebootAndReconnect(BleOtaGatt.REBOOT_RECONNECT_TIMEOUT_MS)) {
            return OtaUpgradeOutcome.Failed("外设重启后自动回连超时，请检查外设状态后重新连接")
        }

        val after = try {
            awaitBootVerificationResult(onProgress, image.sizeBytes, isCancelled)
        } catch (error: Exception) {
            return OtaUpgradeOutcome.Failed("回连后查询固件版本失败：${error.message}")
        } ?: return OtaUpgradeOutcome.Failed("等待新固件启动自检超时或已取消")

        return evaluatePostBoot(before, after, image)
    }

    private fun prepareUpgrade(
        image: ValidatedOtaImage,
        expectedBoardProfile: String?,
        onProgress: (OtaTransferProgress) -> Unit,
    ): Pair<OtaFirmwareInfo?, OtaUpgradeOutcome?> {
        if (!transport.isConnected()) {
            return null to OtaUpgradeOutcome.Failed("外设蓝牙未连接，无法发起升级")
        }
        val before = try {
            onProgress(OtaTransferProgress(OtaPhase.PREPARING, 0, image.sizeBytes, "正在查询外设分区状态…"))
            queryInfo()
        } catch (error: Exception) {
            return null to OtaUpgradeOutcome.Failed("读取外设版本失败：${error.message}")
        }
        if (before.state == "pending_verify") {
            return null to OtaUpgradeOutcome.Failed("外设当前固件尚未完成启动自检，请稍后重试")
        }
        if (image.sizeBytes > before.maxBytes) {
            return null to OtaUpgradeOutcome.Failed("固件体积 ${image.sizeBytes} 字节超过目标分区上限 ${before.maxBytes}")
        }
        if (expectedBoardProfile != null) {
            if (before.boardProfile !in BoardProfiles.ALL) {
                return null to OtaUpgradeOutcome.Failed(
                    "外设未上报合法板型画像（${before.boardProfile.ifBlank { "缺失" }}），拒绝内置升级：" +
                        "请先通过高级入口或 USB 更新一次固件",
                )
            }
            if (before.boardProfile != expectedBoardProfile) {
                return null to OtaUpgradeOutcome.Failed(
                    "外设板型画像 ${before.boardProfile} 与内置固件板型 $expectedBoardProfile 不匹配，" +
                        "拒绝升级以免跨板型错刷",
                )
            }
            if (image.embeddedProfile != expectedBoardProfile) {
                return null to OtaUpgradeOutcome.Failed(
                    "内置固件镜像内嵌板型画像 ${image.embeddedProfile ?: "缺失"} 与目标板型 " +
                        "$expectedBoardProfile 不符，拒绝升级",
                )
            }
        }
        return before to null
    }

    private fun streamImageAndEnd(
        image: ValidatedOtaImage,
        chunkSize: Int,
        windowBytes: Int,
        useWriteWithoutResponse: Boolean,
        onProgress: (OtaTransferProgress) -> Unit,
        isCancelled: () -> Boolean,
    ): OtaUpgradeOutcome? {
        val total = image.sizeBytes
        var offset = 0
        var windowSent = 0
        return try {
            while (offset < total) {
                if (isCancelled()) {
                    bestEffortAbort()
                    onProgress(OtaTransferProgress(OtaPhase.CANCELLED, offset, total, "用户已中止无线升级"))
                    return OtaUpgradeOutcome.Cancelled
                }
                val chunkLen = minOf(chunkSize, total - offset)
                val packet = buildChunkPacket(offset, image.bytes, chunkLen)
                transport.writeDataChunk(packet, withResponse = !useWriteWithoutResponse)
                offset += chunkLen
                windowSent += chunkLen
                onProgress(
                    OtaTransferProgress(
                        OtaPhase.TRANSFERRING,
                        offset,
                        total,
                        "无线传输中 ${offset * 100 / total}%（${offset / 1024} / ${total / 1024} KB）",
                    )
                )
                if ((offset == total) || (windowBytes > 0 && windowSent >= windowBytes)) {
                    val ack = transport.flushAck(offset, windowBytes > 0, BleOtaGatt.ACK_TIMEOUT_MS)
                    if (ack != "ack $offset") {
                        bestEffortAbort()
                        return OtaUpgradeOutcome.Failed("外设分块确认失败：$ack")
                    }
                    windowSent = 0
                }
            }
            onProgress(OtaTransferProgress(OtaPhase.VERIFYING, total, total, "正在校验整包 SHA-256 与镜像头…"))
            transport.sendControl("ota_end")
            null
        } catch (error: Exception) {
            bestEffortAbort()
            OtaUpgradeOutcome.Failed("无线升级中断：${error.message}")
        }
    }

    private fun buildChunkPacket(offset: Int, source: ByteArray, chunkLen: Int): ByteArray {
        val packet = ByteArray(BleOtaGatt.PACKET_HEADER_BYTES + chunkLen)
        ByteBuffer.wrap(packet, 0, BleOtaGatt.PACKET_HEADER_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(offset)
        System.arraycopy(source, offset, packet, BleOtaGatt.PACKET_HEADER_BYTES, chunkLen)
        return packet
    }

    private fun awaitBootVerificationResult(
        onProgress: (OtaTransferProgress) -> Unit,
        total: Int,
        isCancelled: () -> Boolean,
    ): OtaFirmwareInfo? {
        val deadlineMs = System.currentTimeMillis() + 12_000L
        while (true) {
            val info = runCatching { queryInfo() }.getOrElse { err ->
                // 若新固件自检失败触发回滚二次重启，链路会再次短暂断开，重新等待重连。
                if (System.currentTimeMillis() >= deadlineMs || isCancelled()) throw err
                onProgress(OtaTransferProgress(OtaPhase.RECONNECTING, total, total, "检测到外设二次重启，等待回滚后重连…"))
                if (!transport.waitRebootAndReconnect(BleOtaGatt.REBOOT_RECONNECT_TIMEOUT_MS)) {
                    throw err
                }
                return@getOrElse queryInfo()
            }
            if (info.state != "pending_verify") {
                return info
            }
            if (isCancelled() || System.currentTimeMillis() >= deadlineMs) {
                return null
            }
            onProgress(OtaTransferProgress(OtaPhase.RECONNECTING, total, total, "外设已重启，正在等待新固件自检确认…"))
            sleepMs(500L)
        }
    }

    private fun evaluatePostBoot(
        before: OtaFirmwareInfo,
        after: OtaFirmwareInfo,
        image: ValidatedOtaImage,
    ): OtaUpgradeOutcome {
        if (after.rollbackDetected) {
            return OtaUpgradeOutcome.RolledBack(
                before = before,
                after = after,
                reason = "新固件启动自检失败，已自动回滚至 ${after.slot}（版本 ${after.version}）",
            )
        }
        val slotSwitched = after.slot != before.slot
        val shaMatched = after.runningSha256.equals(image.sha256Hex, ignoreCase = true)
        if (slotSwitched || shaMatched) {
            return OtaUpgradeOutcome.Succeeded(before = before, after = after)
        }
        return OtaUpgradeOutcome.RolledBack(
            before = before,
            after = after,
            reason = "重启后仍运行原分区 ${after.slot}（版本 ${after.version}），升级未生效",
        )
    }

    private fun bestEffortAbort() {
        runCatching {
            if (transport.isConnected()) transport.sendControl("ota_abort")
        }
    }
}
