package com.obot.app.agent

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class OpenApiRiskConfigTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `computer control defaults off with safe risk guard and stable port`() {
        val config = AgentConfig()
        assertFalse(config.apiEnabled)
        assertEquals(AgentConfig.DEFAULT_API_PORT, config.apiPort)
        assertEquals(com.obot.app.executor.BlePointerPolicy.AUTO, config.pointerPolicy)
        assertEquals(com.obot.app.ui.ThemeMode.SYSTEM, config.themeMode)
        assertTrue(config.riskGuardEnabled)
        assertEquals("", config.deviceId)
        assertEquals("", config.deviceName)
    }

    @Test
    fun `enabled computer control no longer requires a bearer token`() {
        val base = testAgentConfig()
        assertEquals(null, base.copy(apiEnabled = true).validationError())
        assertTrue(base.copy(apiPort = 80).validationError()!!.contains("端口"))
    }

    @Test
    fun `computer control and risk guard persist through encrypted snapshot and passphrase backup`() {
        val secrets = InMemorySecretStore()
        val store = LocalAgentStore(context, secrets)
        val config = testAgentConfig(vlmModel = "private-model").copy(
            apiEnabled = true,
            apiPort = 18765,
            pointerPolicy = com.obot.app.executor.BlePointerPolicy.FORCE_REL,
            themeMode = com.obot.app.ui.ThemeMode.DARK,
            riskGuardEnabled = false,
            deviceId = "1b538e483da5da4a3cbdc1b23c1b96e3",
            deviceName = "MEIZU20-96E3",
        )
        store.saveConfig(config)
        // 全对象快照往返：任何字段（含新增身份字段）丢失都会被这条断言拦住。
        val saved = LocalAgentStore(context, secrets).loadConfig()
        assertEquals(config, saved)
        assertTrue(saved.deviceId.isNotBlank())
        assertEquals("MEIZU20-96E3", saved.deviceName)

        val passphrase = "fixture backup passphrase".toCharArray()
        val backup = store.exportBackup(passphrase)
        assertFalse(backup.contains("legacy-token"))
        // 恢复到独立存储实例再读回，确保断言真的覆盖 export→restore 链路。
        val restoredStore = LocalAgentStore(context, InMemorySecretStore())
        restoredStore.restoreBackup(backup, passphrase)
        val restored = restoredStore.loadConfig()
        assertEquals(18765, restored.apiPort)
        assertEquals(config.pointerPolicy, restored.pointerPolicy)
        assertEquals(config.themeMode, restored.themeMode)
        assertTrue(restored.apiEnabled)
        assertFalse(restored.riskGuardEnabled)
        assertEquals(saved.deviceId, restored.deviceId)
        assertEquals(saved.deviceName, restored.deviceName)
    }

    @Test
    fun `legacy snapshot lazily fills device id and default name`() {
        val legacy = """
            {"version":2,"config":{"vlm_profiles":[],"active_vlm_profile_id":null,"hid_token":"","scope_mode":"DAILY",
            "announce_steps":false,"max_steps":40,"stuck_threshold":3,"capture_short_side":720,
            "api_token":"old-token","max_history":30,"history_days":7},"task_records":[],"user_memory":{},"pairing":null}
        """.trimIndent()
        val state = AgentState.decode(legacy)
        assertFalse(state.config.apiEnabled)
        assertEquals(AgentConfig.DEFAULT_API_PORT, state.config.apiPort)
        assertEquals(com.obot.app.executor.BlePointerPolicy.AUTO, state.config.pointerPolicy)
        assertEquals(com.obot.app.ui.ThemeMode.SYSTEM, state.config.themeMode)
        assertFalse(state.encode().contains("api_token"))
        assertTrue(state.config.riskGuardEnabled)
        assertEquals("", state.config.deviceId)

        val secrets = InMemorySecretStore()
        val store = LocalAgentStore(context, secrets)
        secrets.write(LocalAgentStore.STATE, legacy)
        val loaded = store.deviceConfig()
        assertTrue(loaded.deviceId.isNotBlank())
        assertTrue(loaded.deviceName.isNotBlank())
        // 惰性补齐后立即落盘固定，多次读取稳定一致。
        assertEquals(loaded.deviceId, LocalAgentStore(context, secrets).deviceConfig().deviceId)
        assertEquals(loaded.deviceName, LocalAgentStore(context, secrets).deviceConfig().deviceName)
    }

    @Test
    fun `default device name derives from model and id suffix`() {
        val id = "0123456789abcdef0123456789abcdef"
        val name = DeviceIdentity.defaultName("My Phone (X)", id)
        assertTrue(name.startsWith("MyPhoneX-"))
        assertTrue(name.endsWith("CDEF"))
        assertEquals("CDEF", DeviceIdentity.shortSuffix(id))
        assertEquals(name, DeviceIdentity.defaultName("My Phone (X)", id))
        assertNotEquals(name, DeviceIdentity.defaultName("My Phone (X)", "fedcba98765432100123456789abc000"))
    }

    @Test
    fun `device name mutation rejects empty and overlong names`() {
        assertEquals("device_name 不能为空", DeviceIdentity.mutationError("  "))
        assertTrue(DeviceIdentity.mutationError("x".repeat(33)).orEmpty().contains("device_name"))
        assertEquals(null, DeviceIdentity.mutationError("#01号机"))
        assertEquals(null, DeviceIdentity.mutationError("ok"))
        assertTrue(DeviceIdentity.mutationError("ab").orEmpty().contains("控制字符"))
    }

    @Test
    fun `ensure keeps existing identity and fills only missing fields`() {
        val existing = AgentConfig(deviceId = "abc", deviceName = "#01号机")
        assertEquals(existing, DeviceIdentity.ensure(existing, "model") { "generated" })
        val filled = DeviceIdentity.ensure(AgentConfig(), "Model") { "0123456789abcdef" }
        assertEquals("0123456789abcdef", filled.deviceId)
        assertTrue(filled.deviceName.startsWith("Model-"))
    }
}
