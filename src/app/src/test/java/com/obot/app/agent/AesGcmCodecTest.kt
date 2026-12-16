package com.obot.app.agent

import java.util.Base64
import javax.crypto.KeyGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AesGcmCodecTest {
    private fun key() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun `round trip restores the secret and never stores plaintext`() {
        val secretKey = key()
        val plain = "sk-very-secret-value"
        val payload = AesGcmCodec.encrypt(secretKey, plain)
        val encoded = Base64.getEncoder().encodeToString(payload)
        assertNotEquals(plain, encoded)
        assertEquals(plain, AesGcmCodec.decrypt(secretKey, payload))
    }

    @Test
    fun `ciphertext from another key cannot be decrypted`() {
        val payload = AesGcmCodec.encrypt(key(), "another-secret")
        assertNull(AesGcmCodec.decrypt(key(), payload))
    }

    @Test
    fun `tampered ciphertext is rejected`() {
        val secretKey = key()
        val payload = AesGcmCodec.encrypt(secretKey, "secret").copyOf()
        payload[payload.lastIndex] = (payload[payload.lastIndex].toInt() xor 0x01).toByte()
        assertNull(AesGcmCodec.decrypt(secretKey, payload))
    }
}
