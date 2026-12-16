package com.obot.app.agent

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Abstraction so persistence tests can run on the JVM without a device keystore. */
internal interface SecretStore {
    fun read(key: String): String?
    fun write(key: String, value: String)
    fun ensureDurable() = Unit
    fun retireLegacy() = Unit
}

/** AES-GCM framing, kept pure so the JVM tests exercise the real cipher logic. */
internal object AesGcmCodec {
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    fun encrypt(key: SecretKey, plain: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val payload = ByteArray(iv.size + encrypted.size)
        System.arraycopy(iv, 0, payload, 0, iv.size)
        System.arraycopy(encrypted, 0, payload, iv.size, encrypted.size)
        return payload
    }

    fun decrypt(key: SecretKey, payload: ByteArray): String? {
        if (payload.size <= IV_BYTES) return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, payload.copyOfRange(0, IV_BYTES)))
            String(cipher.doFinal(payload.copyOfRange(IV_BYTES, payload.size)), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }
}

/** Writes one authenticated snapshot and verifies the candidate before replacing the live file. */
internal class EncryptedAgentFile(private val file: File) {
    fun read(key: () -> SecretKey): String? {
        val payload = try {
            Files.readAllBytes(file.toPath())
        } catch (_: NoSuchFileException) {
            return null
        }
        return checkNotNull(AesGcmCodec.decrypt(key(), payload)) { "本机加密数据无法读取" }
    }

    fun write(key: SecretKey, value: String) {
        val payload = AesGcmCodec.encrypt(key, value)
        val candidate = File.createTempFile("agent_state_", ".enc", file.parentFile)
        try {
            FileOutputStream(candidate).use {
                it.write(payload)
                it.fd.sync()
            }
            check(AesGcmCodec.decrypt(key, candidate.readBytes()) == value) { "加密快照校验失败" }
            Files.move(candidate.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            syncDirectory()
        } finally {
            candidate.delete()
        }
    }

    fun syncDirectory() {
        val directory = checkNotNull(file.parentFile)
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
        directory.parentFile?.let { parent ->
            FileChannel.open(parent.toPath(), StandardOpenOption.READ).use { it.force(true) }
        }
    }
}

/** One authenticated snapshot, with read-only access to keys from the old layout for migration. */
internal class AndroidKeystoreSecretStore(context: Context) : SecretStore {
    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val snapshot = EncryptedAgentFile(File(context.noBackupFilesDir, "agent_state.enc"))
    private val keyStore: KeyStore by lazy { KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) } }

    override fun read(key: String): String? {
        if (key == LocalAgentStore.STATE) return snapshot.read(::keyForRead)
        val encoded = prefs.getString(key, null) ?: return null
        val payload = Base64.getDecoder().decode(encoded)
        return checkNotNull(AesGcmCodec.decrypt(keyForRead(), payload)) { "本机旧版密钥无法读取" }
    }

    override fun write(key: String, value: String) {
        require(key == LocalAgentStore.STATE)
        snapshot.write(keyForWrite(), value)
    }

    private fun keyForRead(): SecretKey =
        checkNotNull(keyStore.getKey(ALIAS, null) as? SecretKey) { "缺少本机加密密钥" }

    override fun ensureDurable() = snapshot.syncDirectory()

    override fun retireLegacy() {
        if (prefs.all.isNotEmpty()) {
            ensureDurable()
            check(prefs.edit().clear().commit()) { "无法清理已迁移的密钥" }
        }
    }

    private fun keyForWrite(): SecretKey {
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        const val PREFS = "local_agent_secrets"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "obot_local_agent_key"
    }
}
