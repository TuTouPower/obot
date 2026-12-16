package com.obot.app.bridge

import android.content.Context
import org.json.JSONException
import org.json.JSONObject
import java.io.InputStream

/** 板型画像：固件按 Flash/PSRAM 布局上报，内置升级只能同板型镜像互刷（t0196）。 */
object BoardProfiles {
    const val GENERIC_4M = "generic_4m"
    const val VOICE_16M = "voice_16m"

    val ALL: Set<String> = setOf(GENERIC_4M, VOICE_16M)

    fun maxBytesFor(profile: String): Int = when (profile) {
        GENERIC_4M -> 0x1F0000
        VOICE_16M -> 3 * 1024 * 1024
        else -> 0
    }
}

/** APK `assets/firmware/manifest.json` 中单个板型的内置配套固件元数据。 */
data class BundledFirmwareManifest(
    val schema: Int,
    val boardProfile: String,
    val version: String,
    val chip: String,
    val chipId: Int,
    val fileName: String,
    val sizeBytes: Int,
    val sha256: String,
    val maxBytes: Int,
)

/** schema 2 双板型清单：generic_4m 与 voice_16m 两档完整性缺一不可。 */
data class BundledFirmwareManifests(
    val profiles: Map<String, BundledFirmwareManifest>,
) {
    fun forProfile(profile: String): BundledFirmwareManifest? = profiles[profile]
}

/** 已通过清单 SHA-256、ESP32-S3 镜像头与内嵌版本/板型核验的内置固件。 */
data class BundledFirmwareImage(
    val manifest: BundledFirmwareManifest,
    val image: ValidatedOtaImage,
)

/** 内置固件资产读取接缝；生产实现读 APK assets，单测注入内存流。 */
interface BundledFirmwareSource {
    fun loadManifests(): BundledFirmwareManifests
    fun openImage(fileName: String): InputStream
}

class AssetBundledFirmwareSource(
    private val context: Context,
    private val directory: String = "firmware",
) : BundledFirmwareSource {
    override fun loadManifests(): BundledFirmwareManifests {
        val raw = context.assets.open("$directory/manifest.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        return BundledFirmwareManifestParser.parse(raw)
    }

    override fun openImage(fileName: String): InputStream = context.assets.open("$directory/$fileName")
}

object BundledFirmwareManifestParser {
    private const val SCHEMA = 2
    private const val CHIP_NAME = "esp32-s3"
    private const val CHIP_ID = 0x0009
    private val VERSION_REGEX = Regex("""^[0-9]+\.[0-9]+\.[0-9]+(?:[-+][0-9A-Za-z.-]+)?$""")
    private val SHA256_REGEX = Regex("""^[0-9a-fA-F]{64}$""")

    fun parse(raw: String): BundledFirmwareManifests {
        val json = try {
            JSONObject(raw)
        } catch (error: JSONException) {
            throw OtaValidationException("内置固件清单 JSON 非法：${error.message}")
        }
        val schema = json.optInt("schema", -1)
        if (schema != SCHEMA) {
            throw OtaValidationException("内置固件清单 schema 不受支持（$schema）")
        }
        val profilesJson = json.optJSONObject("profiles")
            ?: throw OtaValidationException("内置固件清单缺少 profiles 双板型条目")
        val keys = profilesJson.keys().asSequence().toSet()
        if (keys != BoardProfiles.ALL) {
            throw OtaValidationException(
                "内置固件清单必须包含全部板型画像 ${BoardProfiles.ALL}（实际 $keys）",
            )
        }
        val profiles = BoardProfiles.ALL.associateWith { profile ->
            parseProfileEntry(profile, profilesJson.optJSONObject(profile)
                ?: throw OtaValidationException("内置固件清单缺少 $profile 板型条目"))
        }
        return BundledFirmwareManifests(profiles)
    }

    private fun parseProfileEntry(profile: String, json: JSONObject): BundledFirmwareManifest {
        val boardProfile = json.optString("boardProfile", "").trim()
        if (boardProfile != profile) {
            throw OtaValidationException("内置固件清单 $profile 条目的 boardProfile 与板型不符（$boardProfile）")
        }
        val version = json.optString("version", "").trim()
        if (!VERSION_REGEX.matches(version)) {
            throw OtaValidationException("内置固件清单 $profile 版本号不是语义版本：$version")
        }
        val chip = json.optString("chip", "").trim().lowercase()
        if (chip != CHIP_NAME) {
            throw OtaValidationException("内置固件清单 $profile 目标芯片不是 ESP32-S3（$chip）")
        }
        val chipId = json.optInt("chipId", -1)
        if (chipId != CHIP_ID) {
            throw OtaValidationException("内置固件清单 $profile 目标芯片 ID 不匹配（0x${chipId.toString(16)}）")
        }
        val fileName = json.optString("fileName", "").trim()
        if (!isSafeAssetFileName(fileName)) {
            throw OtaValidationException("内置固件清单 $profile 文件名非法：$fileName")
        }
        val sizeBytes = json.optInt("sizeBytes", 0)
        if (sizeBytes < OtaImageValidator.MIN_IMAGE_BYTES) {
            throw OtaValidationException("内置固件清单 $profile 体积非法：$sizeBytes")
        }
        val sha256 = json.optString("sha256", "").trim().lowercase()
        if (!SHA256_REGEX.matches(sha256)) {
            throw OtaValidationException("内置固件清单 $profile SHA-256 非法：$sha256")
        }
        val maxBytes = json.optInt("maxBytes", 0)
        if (maxBytes != BoardProfiles.maxBytesFor(profile)) {
            throw OtaValidationException(
                "内置固件清单 $profile 单槽上限非法：$maxBytes（期望 ${BoardProfiles.maxBytesFor(profile)}）",
            )
        }
        return BundledFirmwareManifest(
            schema = SCHEMA,
            boardProfile = profile,
            version = version,
            chip = chip,
            chipId = chipId,
            fileName = fileName,
            sizeBytes = sizeBytes,
            sha256 = sha256,
            maxBytes = maxBytes,
        )
    }

    private fun isSafeAssetFileName(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." && !name.contains('/') && !name.contains('\\')
}

object BundledFirmwareLoader {
    fun load(source: BundledFirmwareSource, boardProfile: String): BundledFirmwareImage {
        if (boardProfile !in BoardProfiles.ALL) {
            throw OtaValidationException(
                "外设未上报合法板型画像（${boardProfile.ifBlank { "缺失" }}），拒绝内置升级：" +
                    "请先通过高级入口或 USB 更新一次固件",
            )
        }
        val manifest = source.loadManifests().forProfile(boardProfile)
            ?: throw OtaValidationException("内置配套固件缺少 $boardProfile 板型镜像，拒绝内置升级")
        val image = source.openImage(manifest.fileName).use { input ->
            OtaImageValidator.validate(manifest.fileName, input, maxBytes = manifest.maxBytes)
        }
        if (image.sizeBytes != manifest.sizeBytes) {
            throw OtaValidationException(
                "内置固件体积与清单不一致（实际 ${image.sizeBytes}，清单 ${manifest.sizeBytes}）",
            )
        }
        if (!image.sha256Hex.equals(manifest.sha256, ignoreCase = true)) {
            throw OtaValidationException(
                "内置固件 SHA-256 与清单不一致（实际 ${image.sha256Hex}，清单 ${manifest.sha256}）",
            )
        }
        val embedded = image.embeddedVersion
            ?: throw OtaValidationException("内置固件缺少内嵌版本元数据，无法核对清单版本")
        if (embedded != manifest.version) {
            throw OtaValidationException("内置固件内嵌版本 $embedded 与清单 ${manifest.version} 不一致")
        }
        val embeddedProfile = image.embeddedProfile
            ?: throw OtaValidationException("内置固件缺少内嵌板型画像，拒绝内置升级")
        if (embeddedProfile != manifest.boardProfile) {
            throw OtaValidationException(
                "内置固件内嵌板型画像 $embeddedProfile 与清单板型 ${manifest.boardProfile} 不符，拒绝内置升级",
            )
        }
        return BundledFirmwareImage(manifest = manifest, image = image)
    }
}

/** 语义版本比较；无法解析的版本不参与升降级判定。 */
class FirmwareVersion private constructor(
    private val core: List<Int>,
    private val prerelease: List<String>,
) : Comparable<FirmwareVersion> {
    override fun compareTo(other: FirmwareVersion): Int {
        for (index in 0 until maxOf(core.size, other.core.size)) {
            val left = core.getOrElse(index) { 0 }
            val right = other.core.getOrElse(index) { 0 }
            if (left != right) return left.compareTo(right)
        }
        if (prerelease.isEmpty() && other.prerelease.isEmpty()) return 0
        if (prerelease.isEmpty()) return 1
        if (other.prerelease.isEmpty()) return -1
        for (index in 0 until maxOf(prerelease.size, other.prerelease.size)) {
            if (index >= prerelease.size) return -1
            if (index >= other.prerelease.size) return 1
            val left = prerelease[index]
            val right = other.prerelease[index]
            val leftNumber = left.toIntOrNull()
            val rightNumber = right.toIntOrNull()
            val comparison = when {
                leftNumber != null && rightNumber != null -> leftNumber.compareTo(rightNumber)
                leftNumber != null -> -1
                rightNumber != null -> 1
                else -> left.compareTo(right)
            }
            if (comparison != 0) return comparison
        }
        return 0
    }

    override fun equals(other: Any?): Boolean = other is FirmwareVersion && compareTo(other) == 0

    // 与 equals（compareTo 语义）一致：数值段按数值归一（如 alpha.01 与 alpha.1 等价且同哈希）。
    override fun hashCode(): Int {
        val normalizedPrerelease = prerelease.map { it.toIntOrNull()?.toString() ?: it }
        return core.hashCode() * 31 + normalizedPrerelease.hashCode()
    }

    companion object {
        private val REGEX = Regex("""^[vV]?([0-9]+)\.([0-9]+)\.([0-9]+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$""")

        fun parse(raw: String): FirmwareVersion? {
            val match = REGEX.find(raw.trim()) ?: return null
            val core = listOf(match.groupValues[1], match.groupValues[2], match.groupValues[3])
                .map { it.toIntOrNull() ?: return null }
            val prerelease = match.groupValues[4].takeIf { it.isNotBlank() }?.split('.')?.filter { it.isNotBlank() }
                ?: emptyList()
            return FirmwareVersion(core, prerelease)
        }
    }
}

enum class FirmwareUpdateAvailability {
    UPDATE_AVAILABLE,
    UP_TO_DATE,
    UNKNOWN,
}

data class BundledFirmwareComparison(
    val availability: FirmwareUpdateAvailability,
    val peripheralVersion: String,
    val bundledVersion: String,
    val message: String,
)

object BundledFirmwareComparator {
    fun compare(
        peripheralVersion: String,
        manifest: BundledFirmwareManifest?,
        boardProfile: String,
    ): BundledFirmwareComparison {
        if (boardProfile !in BoardProfiles.ALL) {
            return BundledFirmwareComparison(
                availability = FirmwareUpdateAvailability.UNKNOWN,
                peripheralVersion = peripheralVersion,
                bundledVersion = "",
                message = "外设未上报合法板型画像（${boardProfile.ifBlank { "缺失" }}），拒绝内置升级：" +
                    "请先通过高级入口或 USB 更新一次固件",
            )
        }
        if (manifest == null) {
            return BundledFirmwareComparison(
                availability = FirmwareUpdateAvailability.UNKNOWN,
                peripheralVersion = peripheralVersion,
                bundledVersion = "",
                message = "内置配套固件缺少 $boardProfile 板型镜像，拒绝内置升级",
            )
        }
        if (manifest.boardProfile != boardProfile) {
            return BundledFirmwareComparison(
                availability = FirmwareUpdateAvailability.UNKNOWN,
                peripheralVersion = peripheralVersion,
                bundledVersion = manifest.version,
                message = "内置固件板型 ${manifest.boardProfile} 与外设板型 $boardProfile 不匹配，拒绝内置升级",
            )
        }
        val bundled = manifest.version
        if (bundled.isBlank()) {
            return BundledFirmwareComparison(
                availability = FirmwareUpdateAvailability.UNKNOWN,
                peripheralVersion = peripheralVersion,
                bundledVersion = "",
                message = "内置配套固件资产不可用，无法比较版本",
            )
        }
        val peripheralLabel = displayVersion(peripheralVersion)
        if (peripheralLabel.isBlank()) {
            return BundledFirmwareComparison(
                availability = FirmwareUpdateAvailability.UNKNOWN,
                peripheralVersion = peripheralVersion,
                bundledVersion = bundled,
                message = "无法读取外设当前固件版本，暂不能比较内置配套版本",
            )
        }
        val current = FirmwareVersion.parse(peripheralVersion)
        val bundledVersion = FirmwareVersion.parse(bundled)
        if (current == null || bundledVersion == null) {
            return BundledFirmwareComparison(
                availability = FirmwareUpdateAvailability.UNKNOWN,
                peripheralVersion = peripheralVersion,
                bundledVersion = bundled,
                message = "固件版本格式无法比较（外设 v$peripheralLabel，内置 v$bundled）",
            )
        }
        return if (current < bundledVersion) {
            BundledFirmwareComparison(
                availability = FirmwareUpdateAvailability.UPDATE_AVAILABLE,
                peripheralVersion = peripheralVersion,
                bundledVersion = bundled,
                message = "发现配套新版固件：外设 v$peripheralLabel → 内置 v$bundled",
            )
        } else {
            BundledFirmwareComparison(
                availability = FirmwareUpdateAvailability.UP_TO_DATE,
                peripheralVersion = peripheralVersion,
                bundledVersion = bundled,
                message = if (current == bundledVersion) {
                    "当前外设固件已是最新（v$peripheralLabel）"
                } else {
                    "当前外设固件已是最新（v$peripheralLabel，高于内置 v$bundled）"
                },
            )
        }
    }

    private fun displayVersion(raw: String): String = raw.trim().removePrefix("v").removePrefix("V")
}
