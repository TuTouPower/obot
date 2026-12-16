package com.obot.app.agent

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class MultiVlmProfileTest {
    private fun profile(
        id: String = "p1",
        name: String = "DeepSeek Flash",
        template: VlmTemplate = VlmTemplate.DEEPSEEK_OFFICIAL,
        baseUrl: String = VlmTemplate.DEEPSEEK_OFFICIAL.defaultBaseUrl,
        apiKey: String = "test-key",
        model: String = "deepseek-flash",
    ) = VlmProfile(id, name, template, baseUrl, apiKey, model)

    @Test
    fun `templates expose public presets with defaults and no built-in keys`() {
        // t0130 规格变更：新增 OpenCode Go 公开预设，取代此前「仅两模板」断言。
        assertEquals(
            listOf(
                VlmTemplate.DEEPSEEK_OFFICIAL,
                VlmTemplate.CUSTOM_OPENAI_COMPATIBLE,
                VlmTemplate.OPENCODE_GO,
            ),
            VlmTemplate.entries,
        )
        assertEquals("https://api.deepseek.com/v1", VlmTemplate.DEEPSEEK_OFFICIAL.defaultBaseUrl)
        assertEquals("deepseek-chat", VlmTemplate.DEEPSEEK_OFFICIAL.defaultModel)
        assertEquals("", VlmTemplate.CUSTOM_OPENAI_COMPATIBLE.defaultBaseUrl)
        assertEquals("", VlmTemplate.CUSTOM_OPENAI_COMPATIBLE.defaultModel)
        assertEquals("https://opencode.ai/inference/go/openai/v1", VlmTemplate.OPENCODE_GO.defaultBaseUrl)
        assertEquals("hy4-flash", VlmTemplate.OPENCODE_GO.defaultModel)
    }

    @Test
    fun `legacy or unknown template decodes as custom and Go profile round-trips`() {
        val go = profile(
            id = "go",
            name = "Go Flash",
            template = VlmTemplate.OPENCODE_GO,
            baseUrl = VlmTemplate.OPENCODE_GO.defaultBaseUrl,
            apiKey = "go-key",
            model = "hy4-flash",
        )
        val config = AgentConfig().upsertVlmProfile(go).activateVlmProfile("go")
        val encoded = AgentState(config = config).encode()
        assertTrue(encoded, encoded.contains("OPENCODE_GO") && encoded.contains("hy4-flash"))
        assertEquals(config, AgentState.decode(encoded).config)

        val root = org.json.JSONObject(encoded)
        val profiles = root.getJSONObject("config").getJSONArray("vlm_profiles")
        profiles.getJSONObject(0).remove("template")
        val legacyDecoded = AgentState.decode(root.toString()).config.activeVlmProfile()!!
        assertEquals(VlmTemplate.CUSTOM_OPENAI_COMPATIBLE, legacyDecoded.template)
        assertEquals("hy4-flash", legacyDecoded.model)
        assertEquals(VlmTemplate.OPENCODE_GO.defaultBaseUrl, legacyDecoded.baseUrl)
        assertEquals("go-key", legacyDecoded.apiKey)
        assertEquals("go", legacyDecoded.id)
        assertEquals("Go Flash", legacyDecoded.displayName)
        // 以 Go 官方地址手填的自定义配置同样按 Go 契约识别
        assertTrue(legacyDecoded.copy(baseUrl = "https://opencode.ai/inference/go/openai/v1").isOpenCodeGo())

        val unknownRoot = org.json.JSONObject(encoded)
        unknownRoot.getJSONObject("config").getJSONArray("vlm_profiles")
            .getJSONObject(0).put("template", "FUTURE_TEMPLATE")
        assertEquals(
            VlmTemplate.CUSTOM_OPENAI_COMPATIBLE,
            AgentState.decode(unknownRoot.toString()).config.activeVlmProfile()!!.template,
        )
    }

    @Test
    fun `profile validation rejects missing fields and non-http endpoints`() {
        assertNull(profile().validationError())
        assertEquals("请填写模型显示名称", profile(name = "").validationError())
        assertEquals("接口地址须以 http:// 或 https:// 开头", profile(baseUrl = "ftp://x").validationError())
        assertEquals("请填写 API Key", profile(apiKey = " ").validationError())
        assertEquals("请填写模型名", profile(model = "").validationError())
        assertEquals(
            "接口地址格式无效：请检查空格、端口或主机名",
            profile(baseUrl = "http://exa mple.com/v1").validationError(),
        )
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            profile(template = VlmTemplate.CUSTOM_OPENAI_COMPATIBLE, baseUrl = "https://api.example.com/v1").endpoint(),
        )
    }

    @Test
    fun `adding switching and deleting profiles keeps a consistent active id`() {
        val empty = AgentConfig()
        assertEquals("尚未添加多模态大模型配置", empty.vlmValidationError())
        assertNull(empty.activeVlmProfile())

        val first = empty.upsertVlmProfile(profile(id = "p1", name = "一号"))
        assertEquals("p1", first.activeVlmProfileId)
        val second = first.upsertVlmProfile(profile(id = "p2", name = "二号"))
        assertEquals("p1", second.activeVlmProfileId)
        assertEquals(2, second.vlmProfiles.size)
        assertNull(second.validationError())

        val activated = second.activateVlmProfile("p2")
        assertEquals("p2", activated.activeVlmProfileId)
        assertEquals("二号", activated.activeVlmProfile()!!.displayName)
        assertEquals("p1", activated.copy(activeVlmProfileId = null).activeVlmProfile()!!.id)

        val afterDeleteActive = activated.removeVlmProfile("p2")
        assertEquals(listOf("p1"), afterDeleteActive.vlmProfiles.map { it.id })
        assertEquals("p1", afterDeleteActive.activeVlmProfileId)

        val afterDeleteAll = afterDeleteActive.removeVlmProfile("p1")
        assertTrue(afterDeleteAll.vlmProfiles.isEmpty())
        assertNull(afterDeleteAll.activeVlmProfileId)
        assertEquals("尚未添加多模态大模型配置", afterDeleteAll.vlmValidationError())
    }

    @Test
    fun `upserting an existing profile edits it in place and keeps the active selection`() {
        val base = AgentConfig()
            .upsertVlmProfile(profile(id = "p1", name = "一号", model = "deepseek-flash"))
            .upsertVlmProfile(profile(id = "p2", name = "二号"))
        val edited = profile(id = "p1", name = "一号已改名", model = "deepseek-flash-updated")
        val updated = base.upsertVlmProfile(edited)

        assertEquals(2, updated.vlmProfiles.size)
        assertEquals(edited, updated.vlmProfiles.single { it.id == "p1" })
        assertEquals("p1", updated.activeVlmProfileId)
    }

    @Test
    fun `snapshot and passphrase backup round-trip every profile and active selection`() {
        val context: Context = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        val store = LocalAgentStore(context, secrets)
        val config = AgentConfig()
            .upsertVlmProfile(profile(id = "deepseek", name = "DeepSeek Flash"))
            .upsertVlmProfile(
                profile(
                    id = "custom",
                    name = "自定义视觉",
                    template = VlmTemplate.CUSTOM_OPENAI_COMPATIBLE,
                    baseUrl = "https://gateway.example.com/v1",
                    apiKey = "custom-key",
                    model = "vision-flash",
                ),
            )
            .activateVlmProfile("custom")
        store.saveConfig(config)

        val reloaded = LocalAgentStore(context, secrets).loadConfig()
        assertEquals(config, reloaded)
        assertEquals("custom", reloaded.activeVlmProfileId)
        assertEquals("vision-flash", reloaded.activeVlmProfile()!!.model)

        val passphrase = "fixture multi profile passphrase".toCharArray()
        val backup = store.exportBackup(passphrase)
        val target = LocalAgentStore(context, InMemorySecretStore())
        target.restoreBackup(backup, passphrase)
        assertEquals(config, target.loadConfig())
        assertEquals(2, target.loadConfig().vlmProfiles.size)
    }

    @Test
    fun `state encoding stores profiles and active id without legacy flat model fields`() {
        val config = AgentConfig()
            .upsertVlmProfile(profile(id = "a", apiKey = "encrypted-key"))
            .activateVlmProfile("a")
        val encoded = AgentState(config = config).encode()
        assertTrue(encoded, encoded.contains("vlm_profiles"))
        assertTrue(encoded, encoded.contains("active_vlm_profile_id"))
        assertTrue(encoded, !encoded.contains("vlm_base_url"))
        assertEquals(config, AgentState.decode(encoded).config)
    }
}
