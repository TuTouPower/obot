package com.obot.app.agent

import javax.crypto.KeyGenerator
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class EncryptedAgentFileTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `encrypted snapshot round trips all data and rejects the wrong key and tampering`() {
        val file = folder.root.resolve("agent_state.enc")
        val storage = EncryptedAgentFile(file)
        assertNull(storage.read { error("the key should not be needed for missing state") })
        val keyGenerator = KeyGenerator.getInstance("AES").apply { init(256) }
        val key = keyGenerator.generateKey()
        val state = AgentState(
            config = testAgentConfig(vlmModel = "private-model", vlmApiKey = "private-key"),
            records = listOf(TaskRecord("id", "private goal", "finished", createdAtMs = 1)),
            memory = mapOf("profile" to "private memory"),
        )
        storage.write(key, state.encode())
        assertFalse(file.readBytes().toString(Charsets.UTF_8).contains("private"))
        assertEquals(state, AgentState.decode(checkNotNull(storage.read { key })))
        val original = file.readBytes()
        assertThrows(java.security.InvalidKeyException::class.java) {
            storage.write(SecretKeySpec(ByteArray(7), "AES"), AgentState().encode())
        }
        assertEquals(original.toList(), file.readBytes().toList())
        assertThrows(IllegalStateException::class.java) { storage.read { keyGenerator.generateKey() } }
        assertEquals(original.toList(), file.readBytes().toList())

        val corrupted = original.copyOf()
        corrupted[corrupted.lastIndex] = (corrupted.last().toInt() xor 1).toByte()
        file.writeBytes(corrupted)
        assertThrows(IllegalStateException::class.java) { storage.read { key } }
        assertEquals(corrupted.toList(), file.readBytes().toList())
    }
}
