package com.obot.app.agent

import java.util.Collections
import java.util.concurrent.BrokenBarrierException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class LocalAgentStoreTest {
    private class FakeSecrets : SecretStore {
        val values = mutableMapOf<String, String>()
        override fun read(key: String): String? = values[key]
        override fun write(key: String, value: String) { values[key] = value }
    }

    @Test
    fun `task history persists and is bounded by count and age`() {
        val context = RuntimeEnvironment.getApplication()
        val store = LocalAgentStore(context, FakeSecrets())
        val now = 100_000L
        val old = TaskRecord("old", "旧任务", "finished", createdAtMs = now - 31L * 24 * 60 * 60 * 1000)
        val fresh = TaskRecord("new", "新任务", "ask_user", createdAtMs = now)
        store.append(old, now)
        store.append(fresh, now)

        val records = store.loadRecords()
        assertEquals(listOf("new"), records.map { it.id })
        assertEquals("ask_user", records.first().status)
    }

    @Test
    fun `concurrent device field updates cannot roll each other back`() {
        val context = RuntimeEnvironment.getApplication()
        // 每轮都在窗口观察点强制两线程同时进入读-改-写窗口（`beforePersist` 位于锁内、落盘前）：
        // 锁生效时另一方进不来，屏障超时后由 BrokenBarrierException 立即放行；锁失效时两方都拿旧快照
        // 提交，逐轮断言随即变红，不再依赖「最后一轮恰好交错」的调度巧合。
        val windowGate = CyclicBarrier(2)
        val store = LocalAgentStore(context, FakeSecrets()) {
            try {
                windowGate.await(500, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // 锁内单线程无法汇合：说明互斥生效，按串行继续。
            } catch (_: BrokenBarrierException) {
                // 上一轮已判定为串行，屏障处于破损状态，直接放行。
            }
        }
        store.saveConfig(store.deviceConfig().copy(deviceName = "N0", apiPort = 18000))

        val rounds = 4
        val start = CountDownLatch(1)
        val roundSync = CyclicBarrier(2)
        val failures = Collections.synchronizedList(mutableListOf<String>())
        fun verify(round: Int) {
            val snapshot = store.loadConfig()
            if (snapshot.deviceName != "#${round + 1}号机") {
                failures += "第 ${round + 1} 轮改名被回滚：${snapshot.deviceName}"
            }
            if (snapshot.apiPort != 18000 + round + 1) {
                failures += "第 ${round + 1} 轮端口被回滚：${snapshot.apiPort}"
            }
        }

        val pool = Executors.newFixedThreadPool(2)
        try {
            val rename = pool.submit {
                start.await()
                repeat(rounds) { round ->
                    store.updateConfig { it.copy(deviceName = "#${round + 1}号机") }
                    roundSync.await()
                    verify(round)
                    roundSync.await()
                }
            }
            val regroup = pool.submit {
                start.await()
                repeat(rounds) { round ->
                    store.updateConfig { it.copy(apiPort = 18000 + round + 1) }
                    roundSync.await()
                    verify(round)
                    roundSync.await()
                }
            }
            start.countDown()
            rename.get()
            regroup.get()
        } finally {
            pool.shutdownNow()
        }
        // 两个线程都各自更新单字段：每一轮结束时两个字段都必须是本轮写入值，任何一方都不得把对方回滚成旧值。
        assertTrue(failures.joinToString(), failures.isEmpty())
        val final = store.loadConfig()
        assertEquals("#${rounds}号机", final.deviceName)
        assertEquals(18000 + rounds, final.apiPort)
    }

    @Test
    fun `config update applies only touched fields on the latest snapshot`() {
        val context = RuntimeEnvironment.getApplication()
        val store = LocalAgentStore(context, FakeSecrets())
        store.saveConfig(store.deviceConfig().copy(deviceName = "A", riskGuardEnabled = true, apiPort = 19000))
        // 模拟并发端点先写入的风险开关，随后另一端点只改名称：不得把开关回滚成旧值。
        store.saveConfig(store.loadConfig().copy(riskGuardEnabled = false))

        val updated = store.updateConfig { it.copy(deviceName = "B") }
        assertNotNull(updated)
        assertEquals("B", updated!!.deviceName)
        assertEquals(19000, updated.apiPort)
        assertFalse("只改名称的更新不得回滚已写入的风险开关", store.loadConfig().riskGuardEnabled)
        assertEquals("B", store.loadConfig().deviceName)

        // transform 返回 null：参数不合法，必须放弃写入。
        val before = store.loadConfig()
        assertNull(store.updateConfig { null })
        assertEquals(before, store.loadConfig())
    }


    @Test
    fun `legacy snapshot migrates pointer and theme from old prefs once and drops api token`() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("ble_pointer_prefs", Context.MODE_PRIVATE)
            .edit().putString("ble_pointer_policy", "ble_rel").commit()
        context.getSharedPreferences("obot_ui_prefs", Context.MODE_PRIVATE)
            .edit().putString("theme_mode", "dark").commit()
        val secrets = FakeSecrets()
        val legacy = """
            {"version":2,"config":{"vlm_profiles":[],"active_vlm_profile_id":null,"hid_token":"","scope_mode":"DAILY",
            "announce_steps":false,"max_steps":40,"stuck_threshold":3,"capture_short_side":720,
            "api_token":"old-token","max_history":30,"history_days":7},"task_records":[],"user_memory":{}}
        """.trimIndent()
        secrets.write(LocalAgentStore.STATE, legacy)

        val config = LocalAgentStore(context, secrets).loadConfig()
        assertEquals(com.obot.app.executor.BlePointerPolicy.FORCE_REL, config.pointerPolicy)
        assertEquals(com.obot.app.ui.ThemeMode.DARK, config.themeMode)

        val saved = secrets.read(LocalAgentStore.STATE)!!
        assertTrue(saved.contains("\"pointer_policy\":\"ble_rel\""))
        assertTrue(saved.contains("\"theme_mode\":\"dark\""))
        assertFalse(saved.contains("api_token"))
        assertFalse(
            context.getSharedPreferences("ble_pointer_prefs", Context.MODE_PRIVATE)
                .contains("ble_pointer_policy"),
        )
        assertFalse(
            context.getSharedPreferences("obot_ui_prefs", Context.MODE_PRIVATE)
                .contains("theme_mode"),
        )

        // 迁移只发生一次：旧偏好再被写入也不覆盖已迁移快照。
        context.getSharedPreferences("ble_pointer_prefs", Context.MODE_PRIVATE)
            .edit().putString("ble_pointer_policy", "auto").commit()
        assertEquals(
            com.obot.app.executor.BlePointerPolicy.FORCE_REL,
            LocalAgentStore(context, secrets).loadConfig().pointerPolicy,
        )
    }

    @Test
    fun `legacy snapshot migrates only the missing theme field`() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("ble_pointer_prefs", android.content.Context.MODE_PRIVATE)
            .edit().putString("ble_pointer_policy", "ble_rel").commit()
        context.getSharedPreferences("obot_ui_prefs", android.content.Context.MODE_PRIVATE)
            .edit().putString("theme_mode", "dark").commit()
        val secrets = FakeSecrets()
        // 已有 pointer_policy（ble_abs）：迁移不得覆盖它，只补缺失的 theme_mode。
        val legacy = """
            {"version":3,"config":{"vlm_profiles":[],"active_vlm_profile_id":null,"hid_token":"","scope_mode":"DAILY",
            "announce_steps":false,"max_steps":40,"stuck_threshold":3,"capture_short_side":720,
            "pointer_policy":"ble_abs","max_history":30,"history_days":7},"task_records":[],"user_memory":{}}
        """.trimIndent()
        secrets.write(LocalAgentStore.STATE, legacy)

        val config = LocalAgentStore(context, secrets).loadConfig()
        assertEquals(com.obot.app.executor.BlePointerPolicy.FORCE_ABS, config.pointerPolicy)
        assertEquals(com.obot.app.ui.ThemeMode.DARK, config.themeMode)
        // 已有字段的旧偏好键不参与迁移也不删除；仅被迁移的 theme 旧键删除。
        assertTrue(
            context.getSharedPreferences("ble_pointer_prefs", android.content.Context.MODE_PRIVATE)
                .contains("ble_pointer_policy"),
        )
        assertFalse(
            context.getSharedPreferences("obot_ui_prefs", android.content.Context.MODE_PRIVATE)
                .contains("theme_mode"),
        )
    }

}
