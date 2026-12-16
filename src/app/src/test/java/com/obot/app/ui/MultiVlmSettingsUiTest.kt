package com.obot.app.ui

import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import com.obot.app.R
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.SecretStore
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.agent.VlmMultimodalTester
import com.obot.app.agent.VlmProbeOutcome
import com.obot.app.agent.VlmProbeStatus
import com.obot.app.agent.VlmProfile
import com.obot.app.agent.VlmTemplate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class MultiVlmSettingsUiTest {
    private class MemorySecrets : SecretStore {
        val data = mutableMapOf<String, String>()
        override fun read(key: String): String? = data[key]
        override fun write(key: String, value: String) {
            data[key] = value
        }
    }

    private class FakeTester : VlmMultimodalTester {
        var outcome = VlmProbeOutcome(VlmProbeStatus.PASSED, "连接成功，已确认真实看图能力")
        val tested = mutableListOf<VlmProfile>()
        val gates = ArrayDeque<java.util.concurrent.CountDownLatch>()
        val outcomes = ArrayDeque<VlmProbeOutcome>()
        val enteredCount = java.util.concurrent.atomic.AtomicInteger(0)
        val completedCount = java.util.concurrent.atomic.AtomicInteger(0)

        var captureCalls = false
        val registeredCalls = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Call>()

        override fun probe(profile: VlmProfile): VlmProbeOutcome {
            tested += profile
            enteredCount.incrementAndGet()
            gates.removeFirstOrNull()?.await(10, TimeUnit.SECONDS)
            completedCount.incrementAndGet()
            return outcomes.removeFirstOrNull() ?: outcome
        }

        override fun probe(profile: VlmProfile, registerCall: (okhttp3.Call) -> Unit): VlmProbeOutcome {
            if (!captureCalls) return probe(profile)
            tested += profile
            enteredCount.incrementAndGet()
            val call = okhttp3.OkHttpClient().newCall(
                okhttp3.Request.Builder().url("http://127.0.0.1/").build(),
            )
            registerCall(call)
            registeredCalls += call
            val gate = gates.removeFirstOrNull()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while ((gate == null || gate.count > 0) && !call.isCanceled() && System.nanoTime() < deadline) {
                Thread.sleep(5)
            }
            completedCount.incrementAndGet()
            if (call.isCanceled()) {
                return VlmProbeOutcome(VlmProbeStatus.CANCELLED, "探测已取消")
            }
            return outcomes.removeFirstOrNull() ?: outcome
        }
    }

    private lateinit var secrets: MemorySecrets
    private lateinit var tester: FakeTester

    @Before
    fun setUp() {
        secrets = MemorySecrets()
        tester = FakeTester()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        AgentSettingsActivity.vlmTesterFactory = { tester }
    }

    @After
    fun tearDown() {
        AgentSettingsActivity.secretStoreFactory = null
        AgentSettingsActivity.vlmTesterFactory = null
        StandaloneAgentHost.resetForTest()
    }

    private fun idleUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("等待界面异步操作超时", condition())
    }

    private fun AgentSettingsActivity.fillEditor(
        name: String,
        baseUrl: String,
        key: String,
        model: String,
    ) {
        findViewById<EditText>(R.id.etVlmDisplayName).setText(name)
        findViewById<EditText>(R.id.etVlmBase).setText(baseUrl)
        findViewById<EditText>(R.id.etVlmKey).setText(key)
        findViewById<EditText>(R.id.etVlmModel).setText(model)
    }

    private fun AgentSettingsActivity.openModelSheet() {
        openSheet(SettingsSheetKind.MODEL_KEYS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun AgentSettingsActivity.pressSaveProfile() {
        val save = findViewById<Button>(R.id.btnSaveVlmProfile)
        save.performClick()
        idleUntil { save.isEnabled }
    }

    @Test
    fun `save is blocked when the probe reports a text only model`() {
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        activity.openModelSheet()
        activity.findViewById<Button>(R.id.btnAddVlmProfile).performClick()
        activity.fillEditor("纯文本", "https://api.deepseek.com/v1", "k", "text-only")
        tester.outcome = VlmProbeOutcome(
            VlmProbeStatus.NON_MULTIMODAL,
            "该模型不支持图片输入（非多模态模型），欧宝强制要求使用多模态视觉大模型",
        )
        activity.pressSaveProfile()

        val store = LocalAgentStore(RuntimeEnvironment.getApplication(), secrets)
        assertTrue(store.loadConfig().vlmProfiles.isEmpty())
        val status = activity.findViewById<TextView>(R.id.tvVlmProbeStatus).text.toString()
        assertTrue(status, status.contains("不支持图片输入"))
        controller.pause().stop().destroy()
    }

    @Test
    fun `independent test button reports success without saving and lists profiles after save`() {
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        activity.openModelSheet()
        activity.findViewById<Button>(R.id.btnAddVlmProfile).performClick()
        activity.fillEditor("DeepSeek Flash", "https://api.deepseek.com/v1", "key-1", "deepseek-flash")

        val test = activity.findViewById<Button>(R.id.btnTestVlm)
        test.performClick()
        idleUntil { test.isEnabled }
        val store = LocalAgentStore(RuntimeEnvironment.getApplication(), secrets)
        assertTrue("测试按钮不得写入配置", store.loadConfig().vlmProfiles.isEmpty())
        assertTrue(activity.findViewById<TextView>(R.id.tvVlmProbeStatus).text.contains("成功"))
        assertEquals("deepseek-flash", tester.tested.single().model)
        controller.pause().stop().destroy()
    }

    @Test
    fun `profiles can be added switched and deleting the active one falls back to the first`() {
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        activity.openModelSheet()
        val store = LocalAgentStore(RuntimeEnvironment.getApplication(), secrets)

        activity.findViewById<Button>(R.id.btnAddVlmProfile).performClick()
        activity.fillEditor("一号", "https://api.deepseek.com/v1", "k1", "deepseek-flash")
        activity.pressSaveProfile()
        idleUntil { store.loadConfig().vlmProfiles.size == 1 }
        assertEquals("一号", store.loadConfig().activeVlmProfile()!!.displayName)

        activity.findViewById<Button>(R.id.btnAddVlmProfile).performClick()
        activity.findViewById<Spinner>(R.id.spinnerVlmTemplate).setSelection(1)
        activity.fillEditor("二号", "https://gateway.example.com/v1", "k2", "vision-flash")
        activity.pressSaveProfile()
        idleUntil { store.loadConfig().vlmProfiles.size == 2 }
        assertEquals("一号", store.loadConfig().activeVlmProfile()!!.displayName)

        val second = store.loadConfig().vlmProfiles[1]
        assertTrue(activity.findViewById<View>(R.id.llVlmProfileList).findViewWithTag<View>("vlm_profile_${second.id}") != null)
        activity.findViewById<View>(R.id.llVlmProfileList)
            .findViewWithTag<View>("vlm_profile_${second.id}")
            .performClick()
        idleUntil { store.loadConfig().activeVlmProfileId == second.id }
        assertEquals("二号", store.loadConfig().activeVlmProfile()!!.displayName)

        val edit = activity.findViewById<View>(R.id.llVlmProfileList)
            .findViewWithTag<View>("vlm_edit_${second.id}")
        edit.performClick()
        activity.pressDeleteProfile()
        idleUntil { store.loadConfig().vlmProfiles.size == 1 }
        assertEquals("一号", store.loadConfig().activeVlmProfile()!!.displayName)
        assertEquals(VlmTemplate.DEEPSEEK_OFFICIAL, store.loadConfig().activeVlmProfile()!!.template)
        controller.pause().stop().destroy()
    }

    @Test
    fun `editing an existing profile refills fields and saving updates the same profile`() {
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        activity.openModelSheet()
        activity.findViewById<Button>(R.id.btnAddVlmProfile).performClick()
        activity.fillEditor("待编辑", "https://api.deepseek.com/v1", "key-1", "model-1")
        activity.pressSaveProfile()
        val store = LocalAgentStore(RuntimeEnvironment.getApplication(), secrets)
        idleUntil { store.loadConfig().vlmProfiles.size == 1 }
        val saved = store.loadConfig().vlmProfiles.single()

        activity.findViewById<View>(R.id.llVlmProfileList)
            .findViewWithTag<View>("vlm_edit_${saved.id}")
            .performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("待编辑", activity.findViewById<EditText>(R.id.etVlmDisplayName).text.toString())
        assertEquals("https://api.deepseek.com/v1", activity.findViewById<EditText>(R.id.etVlmBase).text.toString())
        assertEquals("key-1", activity.findViewById<EditText>(R.id.etVlmKey).text.toString())
        assertEquals("model-1", activity.findViewById<EditText>(R.id.etVlmModel).text.toString())
        assertEquals(
            VlmTemplate.entries.indexOf(saved.template),
            activity.findViewById<Spinner>(R.id.spinnerVlmTemplate).selectedItemPosition,
        )

        activity.findViewById<EditText>(R.id.etVlmModel).setText("model-2")
        activity.pressSaveProfile()
        idleUntil { store.loadConfig().vlmProfiles.single().model == "model-2" }
        val updated = store.loadConfig().vlmProfiles.single()
        assertEquals(saved.id, updated.id)
        assertEquals("待编辑", updated.displayName)
        fun collectTexts(v: View): List<String> = when (v) {
            is TextView -> listOf(v.text.toString())
            is android.view.ViewGroup -> (0 until v.childCount).flatMap { collectTexts(v.getChildAt(it)) }
            else -> emptyList()
        }
        val listTexts = collectTexts(activity.findViewById<View>(R.id.llVlmProfileList)).joinToString(" | ")
        assertTrue("列表应渲染更新后的模型名，实际=$listTexts", listTexts.contains("model-2"))
        controller.pause().stop().destroy()
    }

    @Test
    fun `save success feedback stays visible in config status after editor closes`() {
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        activity.openModelSheet()
        activity.findViewById<Button>(R.id.btnAddVlmProfile).performClick()
        activity.fillEditor("反馈模型", "https://api.deepseek.com/v1", "key-1", "vision-1")
        activity.pressSaveProfile()

        val configStatus = activity.findViewById<TextView>(R.id.tvConfigStatus).text.toString()
        assertTrue(
            "保存成功提示应包含探测结论且在编辑器关闭后存续，实际=$configStatus",
            configStatus.contains("已保存模型") && configStatus.contains("已确认真实看图能力"),
        )
        assertEquals(View.GONE, activity.findViewById<View>(R.id.llVlmEditor).visibility)
        controller.pause().stop().destroy()
    }

    @Test
    fun `stale probe result does not re-enable buttons or overwrite status of newer probe`() {
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        activity.openModelSheet()
        activity.findViewById<Button>(R.id.btnAddVlmProfile).performClick()
        activity.fillEditor("竞态模型", "https://api.deepseek.com/v1", "key-1", "vision-1")

        val gate1 = java.util.concurrent.CountDownLatch(1)
        val gate2 = java.util.concurrent.CountDownLatch(1)
        tester.gates.add(gate1)
        tester.gates.add(gate2)
        tester.outcomes.add(VlmProbeOutcome(VlmProbeStatus.PASSED, "第一轮迟到结果"))
        tester.outcomes.add(VlmProbeOutcome(VlmProbeStatus.PASSED, "第二轮通过结果"))

        val testButton = activity.findViewById<Button>(R.id.btnTestVlm)
        val saveButton = activity.findViewById<Button>(R.id.btnSaveVlmProfile)
        testButton.performClick()
        idleUntil { tester.enteredCount.get() == 1 }
        assertTrue(!testButton.isEnabled && !saveButton.isEnabled)

        // 重开编辑器（generation 前进）并启动第二轮探测
        activity.findViewById<Button>(R.id.btnAddVlmProfile).performClick()
        activity.fillEditor("竞态模型二", "https://api.deepseek.com/v1", "key-2", "vision-2")
        testButton.performClick()
        idleUntil { tester.enteredCount.get() == 2 }
        assertTrue(!testButton.isEnabled && !saveButton.isEnabled)

        gate1.countDown()
        idleUntil { tester.completedCount.get() == 1 }
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
            assertTrue("旧探测迟到不得解除新探测防重入", !testButton.isEnabled && !saveButton.isEnabled)
        }
        val midStatus = activity.findViewById<TextView>(R.id.tvVlmProbeStatus).text.toString()
        assertTrue("旧探测结果不得覆盖新一轮状态，实际=$midStatus", midStatus.contains("正在测试"))

        gate2.countDown()
        idleUntil { testButton.isEnabled && saveButton.isEnabled }
        val finalStatus = activity.findViewById<TextView>(R.id.tvVlmProbeStatus).text.toString()
        assertTrue(finalStatus, finalStatus.contains("第二轮通过结果"))
        controller.pause().stop().destroy()
    }

    @Test
    fun `zero profiles shows fold guidance text`() {
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        activity.openModelSheet()
        fun collectTexts(v: View): List<String> = when (v) {
            is TextView -> listOf(v.text.toString())
            is android.view.ViewGroup -> (0 until v.childCount).flatMap { collectTexts(v.getChildAt(it)) }
            else -> emptyList()
        }
        val texts = collectTexts(activity.findViewById<View>(R.id.llVlmProfileList)).joinToString(" | ")
        assertTrue(
            "零模型时列表应给出折叠引导文案，实际=$texts",
            texts.contains("尚未添加视觉大模型"),
        )
        controller.pause().stop().destroy()
    }

    @Test
    fun `destroying activity cancels the in-flight probe call through production wiring`() {
        tester.captureCalls = true
        tester.gates.add(java.util.concurrent.CountDownLatch(1))
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        activity.openModelSheet()
        activity.findViewById<Button>(R.id.btnAddVlmProfile).performClick()
        activity.fillEditor("取消模型", "https://api.deepseek.com/v1", "key-1", "vision-1")
        activity.findViewById<Button>(R.id.btnTestVlm).performClick()
        idleUntil { tester.registeredCalls.size == 1 }
        val call = tester.registeredCalls[0]
        assertTrue(!call.isCanceled())
        controller.pause().stop().destroy()
        idleUntil { call.isCanceled() }
    }

    @Test
    fun `stale probe completion does not cancel the newer probe call`() {
        tester.captureCalls = true
        val gate1 = java.util.concurrent.CountDownLatch(1)
        val gate2 = java.util.concurrent.CountDownLatch(1)
        tester.gates.add(gate1)
        tester.gates.add(gate2)
        tester.outcomes.add(VlmProbeOutcome(VlmProbeStatus.PASSED, "第一轮迟到结果"))
        tester.outcomes.add(VlmProbeOutcome(VlmProbeStatus.PASSED, "第二轮通过结果"))
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        activity.openModelSheet()
        activity.findViewById<Button>(R.id.btnAddVlmProfile).performClick()
        activity.fillEditor("竞态取消", "https://api.deepseek.com/v1", "key-1", "vision-1")
        val testButton = activity.findViewById<Button>(R.id.btnTestVlm)
        testButton.performClick()
        idleUntil { tester.registeredCalls.size == 1 }

        activity.findViewById<Button>(R.id.btnAddVlmProfile).performClick()
        activity.fillEditor("竞态取消二", "https://api.deepseek.com/v1", "key-2", "vision-2")
        testButton.performClick()
        idleUntil { tester.registeredCalls.size == 2 }

        gate1.countDown()
        idleUntil { tester.completedCount.get() == 1 }
        repeat(10) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue(
            "旧探测完成不得取消新探测的在途 Call",
            !tester.registeredCalls[1].isCanceled() && !testButton.isEnabled,
        )
        gate2.countDown()
        idleUntil { testButton.isEnabled }
        assertTrue(
            activity.findViewById<TextView>(R.id.tvVlmProbeStatus).text.toString().contains("第二轮通过结果"),
        )
        controller.pause().stop().destroy()
    }

    @Test
    fun `selecting a provider preset fills default base url and model for a new profile`() {
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        activity.openModelSheet()
        activity.findViewById<Button>(R.id.btnAddVlmProfile).performClick()
        // 默认 DeepSeek 预设打开即填默认地址与模型，密钥框保持由用户填写
        assertEquals(
            VlmTemplate.DEEPSEEK_OFFICIAL.defaultBaseUrl,
            activity.findViewById<EditText>(R.id.etVlmBase).text.toString(),
        )
        assertEquals(
            VlmTemplate.DEEPSEEK_OFFICIAL.defaultModel,
            activity.findViewById<EditText>(R.id.etVlmModel).text.toString(),
        )
        assertEquals("", activity.findViewById<EditText>(R.id.etVlmKey).text.toString())

        // 主流路径：不清空已填 DeepSeek 默认值，经 CUSTOM 中转再切 Go 也应覆盖为 Go 默认值
        activity.findViewById<Spinner>(R.id.spinnerVlmTemplate)
            .setSelection(VlmTemplate.entries.indexOf(VlmTemplate.CUSTOM_OPENAI_COMPATIBLE))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            VlmTemplate.DEEPSEEK_OFFICIAL.defaultBaseUrl,
            activity.findViewById<EditText>(R.id.etVlmBase).text.toString(),
        )
        activity.findViewById<Spinner>(R.id.spinnerVlmTemplate)
            .setSelection(VlmTemplate.entries.indexOf(VlmTemplate.OPENCODE_GO))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            VlmTemplate.OPENCODE_GO.defaultBaseUrl,
            activity.findViewById<EditText>(R.id.etVlmBase).text.toString(),
        )
        assertEquals(
            VlmTemplate.OPENCODE_GO.defaultModel,
            activity.findViewById<EditText>(R.id.etVlmModel).text.toString(),
        )
        // 用户自填内容不被后续预设切换覆盖
        activity.findViewById<EditText>(R.id.etVlmBase).setText("https://my.gateway.example.com/v1")
        activity.findViewById<Spinner>(R.id.spinnerVlmTemplate)
            .setSelection(VlmTemplate.entries.indexOf(VlmTemplate.DEEPSEEK_OFFICIAL))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            "https://my.gateway.example.com/v1",
            activity.findViewById<EditText>(R.id.etVlmBase).text.toString(),
        )

        activity.findViewById<Spinner>(R.id.spinnerVlmTemplate)
            .setSelection(VlmTemplate.entries.indexOf(VlmTemplate.OPENCODE_GO))
        shadowOf(Looper.getMainLooper()).idle()
        activity.fillEditor("Go Flash", VlmTemplate.OPENCODE_GO.defaultBaseUrl, "user-key", "hy4-flash")
        activity.pressSaveProfile()
        val store = LocalAgentStore(RuntimeEnvironment.getApplication(), secrets)
        idleUntil { store.loadConfig().vlmProfiles.size == 1 }
        val saved = store.loadConfig().vlmProfiles.single()
        assertEquals(VlmTemplate.OPENCODE_GO, saved.template)

        // 编辑已有配置时切换预设，基线值同样随切换更新
        activity.findViewById<View>(R.id.llVlmProfileList)
            .findViewWithTag<View>("vlm_edit_${saved.id}")
            .performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            VlmTemplate.OPENCODE_GO.defaultBaseUrl,
            activity.findViewById<EditText>(R.id.etVlmBase).text.toString(),
        )
        activity.findViewById<Spinner>(R.id.spinnerVlmTemplate)
            .setSelection(VlmTemplate.entries.indexOf(VlmTemplate.DEEPSEEK_OFFICIAL))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            VlmTemplate.DEEPSEEK_OFFICIAL.defaultBaseUrl,
            activity.findViewById<EditText>(R.id.etVlmBase).text.toString(),
        )
        assertEquals(
            VlmTemplate.DEEPSEEK_OFFICIAL.defaultModel,
            activity.findViewById<EditText>(R.id.etVlmModel).text.toString(),
        )
        controller.pause().stop().destroy()
    }

    @Test
    fun `opening an existing customised profile does not overwrite saved endpoint or model`() {
        val store = LocalAgentStore(RuntimeEnvironment.getApplication(), secrets)
        val saved = VlmProfile(
            id = "custom-go",
            displayName = "Custom Go",
            template = VlmTemplate.OPENCODE_GO,
            baseUrl = "https://my-go.example.com/v1",
            apiKey = "user-key",
            model = "my-go-model",
        )
        store.saveConfig(AgentConfig().upsertVlmProfile(saved))
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        activity.openModelSheet()
        activity.findViewById<View>(R.id.llVlmProfileList)
            .findViewWithTag<View>("vlm_edit_${saved.id}")
            .performClick()
        repeat(10) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals(
            "https://my-go.example.com/v1",
            activity.findViewById<EditText>(R.id.etVlmBase).text.toString(),
        )
        assertEquals(
            "my-go-model",
            activity.findViewById<EditText>(R.id.etVlmModel).text.toString(),
        )
        controller.pause().stop().destroy()
    }

    private fun AgentSettingsActivity.pressDeleteProfile() {
        val delete = findViewById<Button>(R.id.btnDeleteVlmProfile)
        delete.performClick()
        idleUntil { delete.isEnabled }
    }
}
