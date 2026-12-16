package com.obot.app.agent

import java.security.SecureRandom

/**
 * 持久设备身份：`device_id` 只在首见时生成一次并随加密快照/口令备份往返，
 * `device_name` 默认「机型-短尾」。
 * 老快照缺字段时惰性补齐（[ensure]），不做版本迁移。
 */
internal object DeviceIdentity {
    const val UNNAMED = "欧宝"
    private const val ID_BYTES = 16
    private const val SHORT_SUFFIX_CHARS = 4
    private const val MAX_MODEL_CHARS = 20
    private val MODEL_NOISE = Regex("[^A-Za-z0-9\\u4e00-\\u9fa5]+")

    fun generateId(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(ID_BYTES)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** 默认名称：机型清洗后截断 + `device_id` 短尾，保证全局可区分且非空。 */
    fun defaultName(model: String, deviceId: String): String {
        val cleaned = model.replace(MODEL_NOISE, "").take(MAX_MODEL_CHARS).ifBlank { UNNAMED }
        val suffix = shortSuffix(deviceId)
        val base = if (suffix.isEmpty()) cleaned else "$cleaned-$suffix"
        return base.take(AgentConfig.MAX_DEVICE_NAME_CHARS)
    }

    fun shortSuffix(deviceId: String): String =
        deviceId.filter { it.isLetterOrDigit() }.takeLast(SHORT_SUFFIX_CHARS).uppercase()

    /** 老快照惰性补齐：缺失 id 时生成，缺失名称时按机型+短尾补齐。 */
    fun ensure(
        config: AgentConfig,
        model: String,
        idFactory: () -> String = { generateId() },
    ): AgentConfig {
        val id = config.deviceId.trim().ifBlank { idFactory() }
        val name = config.deviceName.trim().ifBlank { defaultName(model, id) }
        if (id == config.deviceId && name == config.deviceName) return config
        return config.copy(
            deviceId = id,
            deviceName = name.take(AgentConfig.MAX_DEVICE_NAME_CHARS),
        )
    }

    /** 远程改名的输入校验：名称非空且有上界。 */
    fun mutationError(name: String): String? {
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) return "device_name 不能为空"
        if (trimmedName.length > AgentConfig.MAX_DEVICE_NAME_CHARS) {
            return "device_name 不得超过 ${AgentConfig.MAX_DEVICE_NAME_CHARS} 个字符"
        }
        if (trimmedName.any { it.isISOControl() }) return "device_name 不能包含控制字符"
        return null
    }
}
