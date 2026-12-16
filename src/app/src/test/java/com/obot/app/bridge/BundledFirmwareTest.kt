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
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class BundledFirmwareTest {

    private fun makeEsp32S3Binary(
        size: Int = 2048,
        version: String = "0.5.0",
        profile: String = "voice_16m",
    ): ByteArray {
        val bytes = ByteArray(size) { 0x5A }
        bytes[0] = 0xE9.toByte()
        bytes[1] = 6
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(12, 0x0009)
            putInt(32, 0xABCD5432.toInt())
        }
        val meta = (
            "OBOT_FW_META:ver=$version;" +
                if (profile.isBlank()) "" else "profile=$profile;"
            ).toByteArray(Charsets.UTF_8)
        System.arraycopy(meta, 0, bytes, 160, meta.size)
        return bytes
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun manifestJson(
        version: String = "0.5.0",
        size: Int = 2048,
        sha: String = sha256Hex(makeEsp32S3Binary(size, version)),
        chip: String = "esp32-s3",
        chipId: Int = 0x0009,
    ): String {
        fun entry(profile: String, maxBytes: Int) = """
            "$profile": {
              "boardProfile": "$profile",
              "version": "$version",
              "chip": "$chip",
              "chipId": $chipId,
              "fileName": "firmware_$profile.bin",
              "sizeBytes": $size,
              "sha256": "$sha",
              "maxBytes": $maxBytes
            }"""
        return """
        {
          "schema": 2,
          "profiles": {
            ${entry("generic_4m", 0x1F0000)},
            ${entry("voice_16m", 3 * 1024 * 1024)}
          }
        }
        """.trimIndent()
    }

    private fun source(json: String, bytes: ByteArray): BundledFirmwareSource =
        object : BundledFirmwareSource {
            override fun loadManifests(): BundledFirmwareManifests =
                BundledFirmwareManifestParser.parse(json)

            override fun openImage(fileName: String): InputStream = ByteArrayInputStream(bytes)
        }

    @Test
    fun `semantic firmware version comparison orders core and prerelease versions`() {
        assertTrue(FirmwareVersion.parse("0.4.0")!! < FirmwareVersion.parse("0.5.0")!!)
        assertTrue(FirmwareVersion.parse("0.4.9")!! < FirmwareVersion.parse("0.4.10")!!)
        assertTrue(FirmwareVersion.parse("0.5.0-rc1")!! < FirmwareVersion.parse("0.5.0")!!)
        assertTrue(FirmwareVersion.parse("v0.5.0")!! == FirmwareVersion.parse("0.5.0")!!)
        assertTrue(FirmwareVersion.parse("0.5.0+build7")!! == FirmwareVersion.parse("0.5.0")!!)
        assertEquals(null, FirmwareVersion.parse("latest"))
        assertEquals(null, FirmwareVersion.parse("0.5"))
    }

    @Test
    fun `firmware version equals hashCode contract holds across build suffix and numeric prerelease`() {
        val withBuild = FirmwareVersion.parse("0.5.0+build7")!!
        val plain = FirmwareVersion.parse("0.5.0")!!
        assertEquals(withBuild, plain)
        assertEquals(withBuild.hashCode(), plain.hashCode())
        assertEquals(setOf(plain), setOf(withBuild))

        val leadingZero = FirmwareVersion.parse("0.5.0-alpha.01")!!
        val normalized = FirmwareVersion.parse("0.5.0-alpha.1")!!
        assertEquals(leadingZero, normalized)
        assertEquals(leadingZero.hashCode(), normalized.hashCode())
        assertTrue(setOf(normalized).contains(leadingZero))
    }

    @Test
    fun `loader accepts build suffix version embedded in image and manifest`() {
        val bytes = makeEsp32S3Binary(2048, "0.5.0+build7")
        val loaded = BundledFirmwareLoader.load(
            source(manifestJson(version = "0.5.0+build7", sha = sha256Hex(bytes)), bytes),
            "voice_16m",
        )
        assertEquals("0.5.0+build7", loaded.manifest.version)
        assertEquals("0.5.0+build7", loaded.image.embeddedVersion)
        assertEquals("voice_16m", loaded.image.embeddedProfile)
    }

    @Test
    fun `manifest parser rejects unsupported schema wrong chip and malformed hashes`() {
        val good = BundledFirmwareManifestParser.parse(manifestJson())
        assertEquals(setOf("generic_4m", "voice_16m"), good.profiles.keys)
        assertEquals("0.5.0", good.forProfile("voice_16m")!!.version)
        assertEquals(0x0009, good.forProfile("generic_4m")!!.chipId)
        assertEquals("firmware_generic_4m.bin", good.forProfile("generic_4m")!!.fileName)
        assertEquals(0x1F0000, good.forProfile("generic_4m")!!.maxBytes)

        for ((label, json) in listOf(
            "schema" to manifestJson().replace("\"schema\": 2", "\"schema\": 3"),
            "single-profile" to manifestJson().replace("\"generic_4m\":", "\"bogus_4m\":"),
            "chip" to manifestJson(chip = "esp32"),
            "chipId" to manifestJson(chipId = 0x0000),
            "version" to manifestJson(version = "latest"),
            "sha" to manifestJson(sha = "xyz"),
        )) {
            try {
                BundledFirmwareManifestParser.parse(json)
                fail("应拒绝非法内置固件清单：$label")
            } catch (_: OtaValidationException) {
            }
        }
    }

    @Test
    fun `loader verifies manifest hash size embedded version and ESP32-S3 header before returning image`() {
        val bytes = makeEsp32S3Binary(2048, "0.5.0")
        val loaded = BundledFirmwareLoader.load(source(manifestJson(sha = sha256Hex(bytes)), bytes), "voice_16m")
        assertEquals("0.5.0", loaded.manifest.version)
        assertEquals(bytes.size, loaded.image.sizeBytes)
        assertEquals(sha256Hex(bytes), loaded.image.sha256Hex)

        for ((label, sourceUnderTest) in listOf(
            "sha mismatch" to source(manifestJson(sha = "0".repeat(64)), bytes),
            "size mismatch" to source(manifestJson(size = 1024, sha = sha256Hex(bytes)), bytes),
            "version mismatch" to source(manifestJson(version = "0.5.1", sha = sha256Hex(bytes)), bytes),
            "bad chip" to source(manifestJson(sha = sha256Hex(bytes)), makeEsp32S3Binary(2048).also { it[12] = 0 }),
        )) {
            try {
                BundledFirmwareLoader.load(sourceUnderTest, "voice_16m")
                fail("应拒绝损坏或错配的内置固件：$label")
            } catch (_: OtaValidationException) {
            }
        }
    }

    @Test
    fun `loader accepts generic 4m image for generic profile and comparator matches`() {
        val genericBytes = makeEsp32S3Binary(2048, "0.5.0", profile = "generic_4m")
        val loaded = BundledFirmwareLoader.load(
            source(manifestJson(sha = sha256Hex(genericBytes)), genericBytes),
            "generic_4m",
        )
        assertEquals("generic_4m", loaded.manifest.boardProfile)
        assertEquals("generic_4m", loaded.image.embeddedProfile)

        val comparison = BundledFirmwareComparator.compare(
            "0.4.0",
            loaded.manifest,
            "generic_4m",
        )
        assertEquals(FirmwareUpdateAvailability.UPDATE_AVAILABLE, comparison.availability)
    }

    @Test
    fun `loader rejects missing or unknown board profile and embedded profile mismatch`() {
        val voiceBytes = makeEsp32S3Binary(2048, "0.5.0", profile = "voice_16m")
        val voiceSource = source(manifestJson(sha = sha256Hex(voiceBytes)), voiceBytes)
        for (profile in listOf("", "unknown_board")) {
            try {
                BundledFirmwareLoader.load(voiceSource, profile)
                fail("应拒绝未上报合法板型画像的外设：'$profile'")
            } catch (error: OtaValidationException) {
                assertTrue(error.message!!.contains("未上报合法板型画像"))
            }
        }

        val genericBytes = makeEsp32S3Binary(2048, "0.5.0", profile = "generic_4m")
        val genericSource = source(
            manifestJson(sha = sha256Hex(genericBytes)),
            genericBytes,
        )
        try {
            BundledFirmwareLoader.load(genericSource, "voice_16m")
            fail("应拒绝内嵌板型与目标板型不符的镜像")
        } catch (error: OtaValidationException) {
            assertTrue(error.message!!.contains("内嵌板型画像"))
        }

        val noProfileBytes = makeEsp32S3Binary(2048, "0.5.0", profile = "")
        try {
            BundledFirmwareLoader.load(
                source(manifestJson(sha = sha256Hex(noProfileBytes)), noProfileBytes),
                "voice_16m",
            )
            fail("应拒绝缺少内嵌板型画像的镜像")
        } catch (error: OtaValidationException) {
            assertTrue(error.message!!.contains("缺少内嵌板型画像"))
        }
    }

    @Test
    fun `loader enforces generic 4m slot bound from manifest`() {
        val oversized = makeEsp32S3Binary(0x1F0000 + 1, "0.5.0", profile = "generic_4m")
        val source = source(
            manifestJson(size = oversized.size, sha = sha256Hex(oversized)),
            oversized,
        )
        try {
            BundledFirmwareLoader.load(source, "generic_4m")
            fail("应拒绝超过 generic_4m 单槽上限的内置镜像")
        } catch (error: OtaValidationException) {
            assertTrue(error.message!!.contains("超过 OTA 分区上限"))
        }
    }

    @Test
    fun `comparator reports update available only when peripheral firmware is older`() {
        val manifest = BundledFirmwareManifestParser.parse(manifestJson(version = "0.5.0"))
            .forProfile("voice_16m")!!

        val older = BundledFirmwareComparator.compare("0.4.0", manifest, "voice_16m")
        assertEquals(FirmwareUpdateAvailability.UPDATE_AVAILABLE, older.availability)
        assertTrue(older.message.contains("0.4.0"))
        assertTrue(older.message.contains("0.5.0"))

        val equal = BundledFirmwareComparator.compare("0.5.0", manifest, "voice_16m")
        assertEquals(FirmwareUpdateAvailability.UP_TO_DATE, equal.availability)
        assertTrue(equal.message.contains("已是最新"))

        val newer = BundledFirmwareComparator.compare("0.6.0", manifest, "voice_16m")
        assertEquals(FirmwareUpdateAvailability.UP_TO_DATE, newer.availability)
        assertTrue(newer.message.contains("已是最新"))

        val unknown = BundledFirmwareComparator.compare("", manifest, "voice_16m")
        assertEquals(FirmwareUpdateAvailability.UNKNOWN, unknown.availability)
        assertFalse(unknown.message.contains("已是最新"))

        val noProfile = BundledFirmwareComparator.compare("0.4.0", manifest, "")
        assertEquals(FirmwareUpdateAvailability.UNKNOWN, noProfile.availability)
        assertTrue(noProfile.message.contains("未上报合法板型画像"))

        val missingManifest = BundledFirmwareComparator.compare("0.4.0", null, "generic_4m")
        assertEquals(FirmwareUpdateAvailability.UNKNOWN, missingManifest.availability)
        assertTrue(missingManifest.message.contains("缺少 generic_4m 板型镜像"))

        val mismatched = BundledFirmwareComparator.compare("0.4.0", manifest, "generic_4m")
        assertEquals(FirmwareUpdateAvailability.UNKNOWN, mismatched.availability)
        assertTrue(mismatched.message.contains("不匹配"))
    }
}
