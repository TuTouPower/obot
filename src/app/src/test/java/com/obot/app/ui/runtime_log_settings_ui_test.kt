package com.obot.app.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.obot.app.R
import com.obot.app.agent.AgentAction
import com.obot.app.agent.AgentFrame
import com.obot.app.agent.Decision
import com.obot.app.agent.HarnessTool
import com.obot.app.agent.InMemorySecretStore
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.ObservationTier
import com.obot.app.agent.ObservationView
import com.obot.app.agent.RuntimeLogStore
import com.obot.app.agent.StandaloneAgentHost
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class RuntimeLogSettingsUiTest {
    @After
    fun resetFactories() {
        AgentSettingsActivity.secretStoreFactory = null
        StandaloneAgentHost.resetForTest()
    }

    private fun app() = RuntimeEnvironment.getApplication()

    private fun storeWith(secrets: InMemorySecretStore) = LocalAgentStore(app(), secrets)

    private fun seedLog(store: LocalAgentStore): RuntimeLogStore {
        val logs = StandaloneAgentHost.runtimeLogStore(app(), store)
        val taskId = logs.beginTask("排障任务", "vlm", "https://vlm.example.com/v1", 1_000L, taskId = "ui-task")
        logs.appendStep(
            taskId = taskId,
            step = 1,
            frame = AgentFrame(1, Base64.getEncoder().encodeToString(byteArrayOf(9, 8, 7)), "d1", 1_100L),
            observation = ObservationView(
                foregroundPackage = "com.MobileTicket",
                elements = listOf("@1 按钮:提交(10,20)"),
                tier = ObservationTier.STRUCTURE_AND_IMAGE,
            ),
            decision = Decision(actions = listOf(AgentAction.Tap(10, 20)), frameSeq = 1, rawResponse = "{}"),
            previous = null,
            tools = setOf(HarnessTool.TAP),
            atMs = 1_200L,
        )
        logs.awaitIdle()
        return logs
    }

    @Test
    fun `settings saves quota boundaries and rejects out of range values`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        val store = storeWith(secrets)
        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val status = activity.findViewById<TextView>(R.id.tvConfigStatus)
            activity.openSheet(SettingsSheetKind.RUNTIME_LOG)
            val quota = activity.findViewById<EditText>(R.id.etRuntimeLogQuotaMb)
            val save = activity.findViewById<Button>(R.id.btnSaveRuntimeLogQuota)
            assertEquals("100", quota.text.toString())

            quota.setText("10")
            save.performClick()
            await { store.loadConfig().runtimeLogQuotaMb == 10 }

            quota.setText("9")
            save.performClick()
            await { status.text.contains("10..1000") }
            assertEquals(10, store.loadConfig().runtimeLogQuotaMb)

            status.text = ""
            quota.setText("1001")
            save.performClick()
            await { status.text.contains("10..1000") }
            assertEquals("运行日志容量上限需在 10..1000 MB", status.text.toString())
            assertEquals(10, store.loadConfig().runtimeLogQuotaMb)

            quota.setText("1000")
            save.performClick()
            await { store.loadConfig().runtimeLogQuotaMb == 1000 }
        }
    }

    @Test
    fun `settings shows usage and clears all retained logs after confirmation`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        val store = storeWith(secrets)
        val logs = seedLog(store)
        assertTrue(logs.usage().usedBytes > 0)

        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.openSheet(SettingsSheetKind.RUNTIME_LOG)
            val usage = activity.findViewById<TextView>(R.id.tvRuntimeLogUsage)
            await { usage.text.contains("MB") }
            val expectedUsage = "${RuntimeLogStore.formatBytes(logs.usage().usedBytes)} / 100 MB"
            assertEquals(expectedUsage, usage.text.toString())

            activity.findViewById<Button>(R.id.btnClearRuntimeLogs).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            await { logs.usage().usedBytes == 0L }
            await { usage.text.toString() == "0 B / 100 MB" }
            assertTrue(logs.listTasks().isEmpty())
        }
    }

    @Test
    fun `settings exports retained logs and screenshots as a valid zip`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        val store = storeWith(secrets)
        seedLog(store)
        val uri = Uri.parse("content://fixture/runtime-log-zip")
        val output = ByteArrayOutputStream()

        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val resolver = shadowOf(activity.contentResolver)
            resolver.registerOutputStreamSupplier(uri) { output }
            activity.openSheet(SettingsSheetKind.RUNTIME_LOG)
            activity.findViewById<Button>(R.id.btnExportRuntimeLogs).performClick()
            val shadow = shadowOf(activity)
            val launch = shadow.nextStartedActivityForResult
            shadow.receiveResult(launch.intent, Activity.RESULT_OK, Intent().setData(uri))
            await { output.size() > 0 }
            val status = activity.findViewById<TextView>(R.id.tvConfigStatus)
            await { status.text.toString() == "运行日志与截图已打包导出（3 个文件）" }
        }

        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                entries[entry.name] = zip.readBytes()
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        assertTrue(entries.containsKey("ui-task/task.json"))
        assertTrue(entries.containsKey("ui-task/steps.jsonl"))
        assertTrue(entries.containsKey("ui-task/step_0001.jpg"))
    }

    @Test
    fun `lowering the quota in settings evicts the oldest retained task`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        val store = storeWith(secrets)
        val root = File(app().filesDir, RuntimeLogStore.DIRECTORY)
        listOf("old-task" to 1_000L, "new-task" to 2_000L).forEach { (id, started) ->
            val dir = File(root, id).apply { mkdirs() }
            File(dir, "task.json").writeText(
                """{"task_id":"$id","goal":"g","started_at_ms":$started,"status":"finished"}""",
            )
            File(dir, "step_0001.jpg").writeBytes(ByteArray(6_000_000))
            File(dir, "steps.jsonl").writeText("""{"kind":"step","step":1,"screenshot":"step_0001.jpg"}""" + "\n")
        }
        val logs = StandaloneAgentHost.runtimeLogStore(app(), store)
        assertTrue(logs.usage().usedBytes > 10L * 1024 * 1024)

        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.openSheet(SettingsSheetKind.RUNTIME_LOG)
            val quota = activity.findViewById<EditText>(R.id.etRuntimeLogQuotaMb)
            val save = activity.findViewById<Button>(R.id.btnSaveRuntimeLogQuota)
            quota.setText("10")
            save.performClick()
            await { !File(root, "old-task").exists() }
            await { logs.usage().usedBytes <= 10L * 1024 * 1024 }
            assertTrue(File(root, "new-task").exists())
        }
    }

    private fun await(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!predicate() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(predicate())
    }
}
