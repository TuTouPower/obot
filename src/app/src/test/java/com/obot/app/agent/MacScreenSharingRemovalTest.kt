package com.obot.app.agent

import com.obot.app.api.ApiAuditLog
import com.obot.app.ui.MainActivity
import com.obot.app.ui.SettingsSheetKind
import com.obot.app.service.ObotAccessibilityService
import com.obot.app.service.StandbyMode
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class MacScreenSharingRemovalTest {

    @Test
    fun `standby mode no longer exposes mac share`() {
        assertFalse(StandbyMode.values().any { it.name == "MAC_SHARE" })
    }

    @Test
    fun `accessibility service no longer exposes mac frame push api`() {
        val methods = ObotAccessibilityService::class.java.declaredMethods.map { it.name }
        assertFalse("内部方法可能被 Kotlin 改名，需按名称片段检查: $methods", methods.any { it.contains("startSharing") })
        assertFalse("内部方法可能被 Kotlin 改名，需按名称片段检查: $methods", methods.any { it.contains("encodeBitmapForMacShare") })
    }

    @Test
    fun `settings keeps hard stop but removes the debug sharing sheet`() {
        assertFalse(SettingsSheetKind.entries.any { it.name == "DEBUG" })
        assertTrue(SettingsSheetKind.entries.any { it.name == "HARD_STOP" })
    }

    @Test
    fun `main activity no longer accepts the open debug share deep link extra`() {
        val fields = MainActivity::class.java.fields.map { it.name } +
            (MainActivity.Companion::class.java.declaredFields.map { it.name })
        assertFalse(fields.contains("EXTRA_OPEN_DEBUG_SHARE"))
    }

    @Test
    fun `agent state drops pairing while still reading legacy snapshots`() {
        val encoded = AgentState().encode()
        assertFalse(encoded.contains("pairing"))

        val legacy = encoded.replace("\"user_memory\":{}", "\"user_memory\":{},\"pairing\":\"legacy-pairing\"")
        val decoded = AgentState.decode(legacy)
        assertFalse(decoded.encode().contains("pairing"))

        val storeMethods = LocalAgentStore::class.java.declaredMethods.map { it.name }
        assertFalse("内部方法可能被 Kotlin 改名，需按名称片段检查: $storeMethods", storeMethods.any { it.contains("savePairing") })
        assertFalse("内部方法可能被 Kotlin 改名，需按名称片段检查: $storeMethods", storeMethods.any { it.contains("loadPairing") })
    }

    @Test
    fun `receiver pairing class is retired`() {
        try {
            Class.forName("com.obot.app.net.ReceiverPairing")
            throw AssertionError("ReceiverPairing 必须已删除")
        } catch (_: ClassNotFoundException) {
            // expected
        }
    }

    @Test
    fun `api audit and runtime log json do not embed retired receiver fields`() {
        val root = Files.createTempDirectory("pairing-fence").toFile()

        ApiAuditLog(root).append(
            remoteAddress = "127.0.0.1:1",
            method = "GET",
            path = "/v1/tasks/current",
            status = 200,
            requestBytes = 0,
            elapsedMs = 3,
        )
        val auditLine = File(root, ApiAuditLog.FILE_NAME).readText().trim()
        val audit = JSONObject(auditLine)
        assertFalse("审计 JSON 不得含已退役 pairing 字段: $auditLine", audit.has("pairing"))
        assertEquals("GET", audit.optString("method"))
        assertEquals("/v1/tasks/current", audit.optString("path"))
        assertEquals(200, audit.optInt("status"))

        val direct = Executor { it.run() }
        val store = RuntimeLogStore(
            root = File(root, "logs"),
            quotaBytes = { 100L * 1024 * 1024 },
            ioExecutor = direct,
        )
        store.beginTask(
            goal = "打开列表页",
            model = "vlm-1",
            baseUrl = "https://vlm.example.com/v1",
            startedAtMs = 1_000L,
            taskId = "task-pairing",
        )
        val steps = File(File(root, "logs"), "task-pairing")
            .resolve(RuntimeLogStore.STEPS_FILE)
            .readText()
        val firstLine = steps.lineSequence().first()
        val taskStart = JSONObject(firstLine)
        assertEquals(RuntimeLogStore.KIND_TASK_START, taskStart.optString("kind"))
        assertFalse("运行日志 JSONL 不得含已退役 pairing 字段: $firstLine", taskStart.has("pairing"))
        assertFalse(steps.contains("pairing"))
    }
}
