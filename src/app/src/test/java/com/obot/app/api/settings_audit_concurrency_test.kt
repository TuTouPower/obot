package com.obot.app.api

import android.content.Context
import com.obot.app.executor.BlePointerPolicy
import com.obot.app.executor.SharedPrefsBlePointerPreferenceStore
import com.obot.app.ui.ThemeMode
import com.obot.app.ui.ThemePreferences
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** t0158/t0198：指针/主题并入配置单锁快照后，审计旧值在 transform 锁内取得，并发 PATCH 链连续。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class SettingsAuditConcurrencyTest {

    private class LatchRuntime : EditionTestRuntime() {
        @Volatile var widenWindow = false
        private val entered = CountDownLatch(2)

        override fun updateConfig(
            transform: (com.obot.app.agent.AgentConfig) -> com.obot.app.agent.AgentConfig?,
        ): com.obot.app.agent.AgentConfig? = super.updateConfig { config ->
            if (widenWindow) {
                entered.countDown()
                runCatching { entered.await(400, TimeUnit.MILLISECONDS) }
            }
            transform(config)
        }
    }

    private class FailingRuntime : EditionTestRuntime() {
        @Volatile var failUpdate = false

        override fun updateConfig(
            transform: (com.obot.app.agent.AgentConfig) -> com.obot.app.agent.AgentConfig?,
        ): com.obot.app.agent.AgentConfig? =
            if (failUpdate) null else super.updateConfig(transform)
    }

    private var auditRoot: File? = null

    @After
    fun tearDown() {
        auditRoot?.deleteRecursively()
    }

    private fun newAudit(): Pair<File, ApiAuditLog> {
        val root = Files.createTempDirectory("obot-settings-audit").toFile()
        auditRoot = root
        return root to ApiAuditLog(root)
    }

    private fun request(body: String) = ApiHttpRequest(
        method = "PATCH",
        path = "/v1/settings",
        query = emptyMap(),
        headers = emptyMap(),
        body = body.toByteArray(),
        remoteAddress = "192.168.1.30",
    )

    private fun changeRows(root: File, field: String): List<Pair<String, String>> {
        val file = File(root, ApiAuditLog.FILE_NAME)
        if (!file.isFile) return emptyList()
        return file.readLines()
            .filter { it.isNotBlank() }
            .map { JSONObject(it) }
            .mapNotNull { entry ->
                val extra = entry.optJSONObject("extra") ?: return@mapNotNull null
                if (extra.optString("change") != field) null else extra.getString("old") to extra.getString("new")
            }
    }

    @Test
    fun `concurrent pointer patches produce a continuous audit chain`() {
        val runtime = LatchRuntime().apply { widenWindow = true }
        val (root, audit) = newAudit()
        val api = OpenApiController(runtime, auditLog = audit)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val futures = listOf("ble_abs", "ble_rel").map { value ->
            pool.submit<Pair<Int, String>> {
                start.await()
                val response = api.handle(request("""{"pointer_policy":"$value"}"""))
                response.status to value
            }
        }
        start.countDown()
        val statuses = futures.map { it.get(10, TimeUnit.SECONDS) }
        pool.shutdown()
        assertTrue(statuses.all { it.first == 200 })

        val rows = changeRows(root, "pointer_policy")
        assertEquals("并发写审计链必须连续：$rows", 2, rows.size)
        assertEquals("auto", rows[0].first)
        assertEquals(rows[0].second, rows[1].first)
        assertEquals(rows[1].second, runtime.pointerPolicy())
    }

    @Test
    fun `config update failure audits nothing and keeps previous config`() {
        val runtime = FailingRuntime().apply { failUpdate = true }
        val (root, audit) = newAudit()
        val api = OpenApiController(runtime, auditLog = audit)

        val response = api.handle(
            request("""{"scope_mode":"DEV_TEST","pointer_policy":"ble_abs","theme_mode":"dark"}"""),
        )

        assertEquals(500, response.status)
        val config = runtime.currentConfig()
        assertEquals(com.obot.app.agent.AgentScopeMode.DAILY, config.scopeMode)
        assertEquals("auto", config.pointerPolicy.storageValue)
        assertEquals("system", config.themeMode.storageValue)
        assertTrue(changeRows(root, "scope_mode").isEmpty())
        assertTrue(changeRows(root, "pointer_policy").isEmpty())
        assertTrue(changeRows(root, "theme_mode").isEmpty())
    }

    @Test
    fun `shared prefs replace policy chain stays continuous under concurrency`() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("ble_pointer_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val secrets = com.obot.app.agent.InMemorySecretStore()
        val store = SharedPrefsBlePointerPreferenceStore(context) {
            com.obot.app.agent.LocalAgentStore(context, secrets)
        }
        store.savePolicy(BlePointerPolicy.AUTO)

        assertEquals(BlePointerPolicy.AUTO, store.replacePolicy(BlePointerPolicy.FORCE_ABS))
        store.savePolicy(BlePointerPolicy.AUTO)

        val values = BlePointerPolicy.entries
        val results = Collections.synchronizedList(mutableListOf<Pair<BlePointerPolicy, BlePointerPolicy>>())
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(6)
        val futures = (0 until 6).map { threadIndex ->
            pool.submit {
                start.await()
                repeat(15) { step ->
                    val next = values[(threadIndex + step) % values.size]
                    val previous = store.replacePolicy(next)
                    results += previous to next
                }
            }
        }
        start.countDown()
        futures.forEach { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()

        val finalValue = store.loadPolicy()
        values.forEach { value ->
            val prevCount = results.count { it.first == value }
            val newCount = results.count { it.second == value }
            val delta = prevCount - newCount
            val expected = when {
                value == BlePointerPolicy.AUTO && finalValue != value -> 1
                value == finalValue && finalValue != BlePointerPolicy.AUTO -> -1
                else -> 0
            }
            assertEquals("链连续性在 $value 不成立", expected, delta)
        }
        assertFalse(results.isEmpty())
    }

    @Test
    fun `theme replaceAndApply returns previous mode`() {
        val context = RuntimeEnvironment.getApplication()
        val secrets = com.obot.app.agent.InMemorySecretStore()
        ThemePreferences.configStoreProvider = { ctx -> com.obot.app.agent.LocalAgentStore(ctx, secrets) }
        try {
            assertEquals(ThemeMode.SYSTEM, ThemePreferences.replaceAndApply(context, ThemeMode.DARK))
            assertEquals(ThemeMode.DARK, ThemePreferences.load(context))
            assertEquals(ThemeMode.DARK, ThemePreferences.replaceAndApply(context, ThemeMode.SYSTEM))
            assertEquals(ThemeMode.SYSTEM, ThemePreferences.load(context))
        } finally {
            ThemePreferences.replaceAndApply(context, ThemeMode.SYSTEM)
            ThemePreferences.configStoreProvider = null
        }
    }
}
