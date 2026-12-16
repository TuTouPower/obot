package com.obot.app.agent

import android.content.Context
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class EncryptedAgentStateTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val legacy get() = context.getSharedPreferences("local_agent", Context.MODE_PRIVATE)

    @Test
    fun `existing plaintext state is retired only after a single committed snapshot`() {
        val secrets = InMemorySecretStore()
        legacy.edit()
            .putString("vlm_model", "private-model")
            .putString("task_records", """[{"id":"old","goal":"private goal","status":"finished","reply":"","steps":0,"createdAtMs":1000}]""")
            .putString("user_memory", """{"profile":"private memory"}""")
            .commit()

        val store = LocalAgentStore(context, secrets)
        assertNull("单模型扁平字段不再迁移", store.loadConfig().activeVlmProfile())
        assertEquals("private goal", store.loadRecords().single().goal)
        assertEquals("private memory", store.loadMemory()["profile"])
        assertFalse(legacy.contains("vlm_model"))
        assertFalse(legacy.contains("task_records"))
        assertFalse(legacy.contains("user_memory"))
        assertEquals("private goal", LocalAgentStore(context, secrets).loadRecords().single().goal)
    }

    @Test
    fun `invalid legacy history cannot be overwritten by appending a task`() {
        val damaged = "{unreadable history"
        legacy.edit().putString("task_records", damaged).commit()
        val store = LocalAgentStore(context, InMemorySecretStore())
        assertThrows(Exception::class.java) {
            store.append(TaskRecord("new", "goal", "finished", createdAtMs = 1000), 1000)
        }
        assertEquals(damaged, legacy.getString("task_records", null))
    }

    @Test
    fun `invalid legacy memory cannot be overwritten by storing a preference`() {
        val damaged = """{"profile":{}}"""
        legacy.edit().putString("user_memory", damaged).commit()
        val store = LocalAgentStore(context, InMemorySecretStore())
        assertThrows(Exception::class.java) { store.putMemory("name", "value") }
        assertEquals(damaged, legacy.getString("user_memory", null))
    }

    @Test
    fun `configuration task history and memory never reappear in ordinary preferences`() {
        val store = LocalAgentStore(context, InMemorySecretStore())
        store.saveConfig(testAgentConfig(vlmModel = "private-model"))
        store.append(TaskRecord("id", "private goal", "finished", createdAtMs = 1000), 1000)
        store.putMemory("profile", "private memory")
        assertTrue(legacy.all.isEmpty())
    }
    @Test
    fun `one snapshot includes complete config secrets and retained data`() {
        val secrets = InMemorySecretStore()
        val store = LocalAgentStore(context, secrets)
        val config = testAgentConfig(
            vlmBaseUrl = "https://vlm.example.com",
            vlmApiKey = "vlm-secret",
            vlmModel = "private-model",
        )
        store.saveConfig(config)
        store.append(TaskRecord("test", "private task", "finished", createdAtMs = 20), 20)
        store.putMemory("language", "中文")
        val restored = LocalAgentStore(context, secrets)
        assertEquals(config, restored.loadConfig())
        assertEquals("private task", restored.loadRecords().single().goal)
        assertEquals(mapOf("language" to "中文"), restored.loadMemory())
        assertEquals(setOf(LocalAgentStore.STATE), secrets.values.keys)
    }

    @Test
    fun `migration failure preserves plaintext source for a retry`() {
        legacy.edit().putString("vlm_model", "before").commit()
        val broken = object : SecretStore {
            override fun read(key: String): String? = null
            override fun write(key: String, value: String) = error("injected write failure")
        }
        assertThrows(IllegalStateException::class.java) {
            LocalAgentStore(context, broken).loadConfig()
        }
        assertEquals("before", legacy.getString("vlm_model", null))
        assertNull(LocalAgentStore(context, InMemorySecretStore()).loadConfig().activeVlmProfile())
    }


    @Test
    fun `legacy settings secrets migrate`() {
        val secrets = InMemorySecretStore()
        secrets.write("hid_token", "legacy-hid-token")
        legacy.edit().putString("scope_mode", "DEV_TEST").commit()
        val retiredPrefs = context.getSharedPreferences("screen_receiver", Context.MODE_PRIVATE)
        retiredPrefs.edit()
            .putString("pairing", "{\"url\":\"https://192.168.0.1:8443/frame\"}")
            .putInt("self_heal_attempts", 2)
            .commit()
        val store = LocalAgentStore(context, secrets)

        // 旧快照中的 hid_token 键已废弃：解码忽略，作用域仍由新配置正常加载。
        assertEquals(AgentScopeMode.DEV_TEST, store.loadConfig().scopeMode)
        // t0198：LEGACY_DEBUG_SHARE_PREFS 清理分支已删除，退役偏好不再被清理（仅不再读取）。
        assertFalse(legacy.contains("scope_mode"))
    }

    @Test
    fun `broken retired debug share payload does not block state migration`() {
        val retiredPrefs = context.getSharedPreferences("screen_receiver", Context.MODE_PRIVATE)
        retiredPrefs.edit().putString("pairing", "broken").commit()
        legacy.edit().putString("scope_mode", "DAILY").commit()
        val secrets = InMemorySecretStore()

        val config = LocalAgentStore(context, secrets).loadConfig()

        assertEquals(AgentScopeMode.DAILY, config.scopeMode)
        assertFalse(legacy.contains("scope_mode"))
    }

    @Test
    fun `portable backup verifies before replacing present data`() {
        val source = LocalAgentStore(context, InMemorySecretStore())
        source.saveConfig(testAgentConfig(vlmModel = "old model"))
        source.append(TaskRecord("test", "private task", "finished", createdAtMs = 50), 50)
        source.putMemory("profile", "private memory")
        val passphrase = "fixture backup passphrase".toCharArray()
        val backup = source.exportBackup(passphrase)
        assertFalse(backup.contains("private"))
        val target = LocalAgentStore(context, InMemorySecretStore())
        target.saveConfig(testAgentConfig(vlmModel = "current model"))
        assertThrows(IllegalArgumentException::class.java) {
            target.restoreBackup(backup, "wrong backup passphrase".toCharArray())
        }
        assertEquals("current model", target.loadConfig().activeVlmProfile()!!.model)
        val tampered = JSONObject(backup)
        val cryptogram = Base64.getDecoder().decode(tampered.getString("payload"))
        cryptogram[cryptogram.lastIndex] = (cryptogram.last().toInt() xor 1).toByte()
        tampered.put("payload", Base64.getEncoder().encodeToString(cryptogram))
        assertThrows(IllegalArgumentException::class.java) {
            target.restoreBackup(tampered.toString(), passphrase)
        }
        assertEquals("current model", target.loadConfig().activeVlmProfile()!!.model)
        source.verifyBackup(backup, passphrase)
        target.restoreBackup(backup, passphrase)
        assertEquals(source.loadConfig(), target.loadConfig())
        assertEquals(source.loadRecords(), target.loadRecords())
        assertEquals(source.loadMemory(), target.loadMemory())
    }

    @Test
    fun `backup defaults to 600000 pbkdf2 iterations and restores default after scoped test override`() {
        assertEquals(600_000, AgentBackup.DEFAULT_ITERATIONS)
        assertEquals(600_000, AgentBackup.currentIterations())

        assertThrows(IllegalArgumentException::class.java) {
            AgentBackup.withIterationsForTest(0) {}
        }
        assertEquals(600_000, AgentBackup.currentIterations())

        assertThrows(IllegalStateException::class.java) {
            AgentBackup.withIterationsForTest(1_000) {
                assertEquals(1_000, AgentBackup.currentIterations())
                val sealed = AgentBackup.seal("{\"v\":1}", "test recovery passphrase".toCharArray())
                assertEquals("{\"v\":1}", AgentBackup.open(sealed, "test recovery passphrase".toCharArray()))
                AgentBackup.withIterationsForTest(500) {
                    assertEquals(500, AgentBackup.currentIterations())
                }
                assertEquals(1_000, AgentBackup.currentIterations())
                error("simulated failure")
            }
        }
        assertEquals(600_000, AgentBackup.currentIterations())

        val fastSealed = AgentBackup.withIterationsForTest(1_000) {
            AgentBackup.seal("{\"v\":1}", "test recovery passphrase".toCharArray())
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentBackup.open(fastSealed, "test recovery passphrase".toCharArray())
        }
    }

}
