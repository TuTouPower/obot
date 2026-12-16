package com.obot.app.bridge

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

class OtaValidationException(message: String) : Exception(message)

data class ValidatedOtaImage(
    val fileName: String,
    val bytes: ByteArray,
    val sha256Hex: String,
    val embeddedVersion: String? = null,
    val embeddedProfile: String? = null,
) {
    val sizeBytes: Int get() = bytes.size
}

/**
 * 升级前本地固件镜像合法性校验：体积上限、ESP32-S3 镜像头/芯片标识/应用描述魔数与全包 SHA-256。
 */
object OtaImageValidator {
    const val MIN_IMAGE_BYTES = 288
    const val DEFAULT_MAX_BYTES = 3 * 1024 * 1024
    private const val ESP_IMAGE_MAGIC: Byte = 0xE9.toByte()
    private const val ESP_CHIP_ID_ESP32S3: Short = 0x0009
    private const val ESP_APP_DESC_OFFSET = 32
    private const val ESP_APP_DESC_MAGIC: Int = 0xABCD5432.toInt()
    private val META_REGEX = Regex("""OBOT_FW_META:ver=([A-Za-z0-9._+\-]+);(?:profile=([A-Za-z0-9_]+);)?""")

    fun validate(
        fileName: String,
        input: InputStream,
        maxBytes: Int = DEFAULT_MAX_BYTES,
    ): ValidatedOtaImage {
        val bytes = readBounded(input, maxBytes)
        if (bytes.isEmpty()) {
            throw OtaValidationException("固件文件为空")
        }
        if (bytes.size < MIN_IMAGE_BYTES) {
            throw OtaValidationException("固件体积过小（${bytes.size} 字节），不是合法镜像")
        }
        if (bytes[0] != ESP_IMAGE_MAGIC) {
            throw OtaValidationException("固件镜像头魔数非法，仅支持 ESP32-S3 应用二进制（.ino.bin）")
        }
        val segmentCount = bytes[1].toInt() and 0xFF
        if (segmentCount !in 1..16) {
            throw OtaValidationException("固件段数量异常（$segmentCount）")
        }
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val chipId = header.getShort(12)
        if (chipId != ESP_CHIP_ID_ESP32S3) {
            throw OtaValidationException("目标芯片不匹配（chip_id=0x${(chipId.toInt() and 0xFFFF).toString(16)}），仅支持 ESP32-S3")
        }
        val appDescMagic = header.getInt(ESP_APP_DESC_OFFSET)
        if (appDescMagic != ESP_APP_DESC_MAGIC) {
            throw OtaValidationException("缺少有效 ESP-IDF 应用描述头，请勿选择 merged 或 bootloader 文件")
        }

        val sha256Hex = MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val embeddedVersion = extractEmbeddedVersion(bytes)
        return ValidatedOtaImage(
            fileName = fileName,
            bytes = bytes,
            sha256Hex = sha256Hex,
            embeddedVersion = embeddedVersion,
            embeddedProfile = extractEmbeddedProfile(bytes),
        )
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                throw OtaValidationException("固件超过 OTA 分区上限（最大 ${maxBytes / 1024} KB）")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private fun extractEmbeddedVersion(bytes: ByteArray): String? {
        val text = String(bytes, StandardCharsets.ISO_8859_1)
        return META_REGEX.find(text)?.groupValues?.getOrNull(1)
    }

    private fun extractEmbeddedProfile(bytes: ByteArray): String? {
        val text = String(bytes, StandardCharsets.ISO_8859_1)
        return META_REGEX.find(text)?.groupValues?.getOrNull(2)?.takeIf { it.isNotBlank() }
    }
}
