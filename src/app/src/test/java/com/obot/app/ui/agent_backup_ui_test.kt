package com.obot.app.ui

import com.obot.app.agent.testAgentConfig
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.children
import com.obot.app.R
import com.obot.app.agent.AgentBackup
import com.obot.app.agent.InMemorySecretStore
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.StandaloneAgentHost
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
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
class AgentBackupUiTest {
    @Before
    fun resetHostBefore() {
        StandaloneAgentHost.resetForTest()
    }

    @After
    fun resetStoreFactory() {
        AgentSettingsActivity.secretStoreFactory = null
        StandaloneAgentHost.resetForTest()
        assertEquals(AgentBackup.DEFAULT_ITERATIONS, AgentBackup.currentIterations())
    }

    @Test
    fun `settings exports through SAF verifies by reading back and restores only with the correct passphrase`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        val store = LocalAgentStore(RuntimeEnvironment.getApplication(), secrets)
        val original = testAgentConfig(vlmModel = "private model")
        val replacement = testAgentConfig(vlmModel = "current model")
        store.saveConfig(original)
        val uri = Uri.parse("content://fixture/backup")
        val output = ByteArrayOutputStream()
        val passphrase = "test recovery passphrase"
        AgentBackup.withIterationsForTest(TEST_KDF_ITERATIONS) {
            Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                val resolver = shadowOf(activity.contentResolver)
                resolver.registerOutputStreamSupplier(uri) { output }
                resolver.registerInputStreamSupplier(uri) { output.toByteArray().inputStream() }
                val status = activity.findViewById<TextView>(R.id.tvConfigStatus)

                selectBackup(activity, R.id.btnExportAgentBackup, uri, passphrase)
                await({ "status=${status.text}" }) {
                    status.text.contains("回读验证成功") || status.text.contains("通过回读验证")
                }
                assertTrue(output.size() > 0)
                assertFalse(output.toString(Charsets.UTF_8.name()).contains("private token"))

                store.saveConfig(replacement)
                selectBackup(activity, R.id.btnRestoreAgentBackup, uri, "invalid test passphrase")
                await({ "status=${status.text}" }) { status.text.contains("恢复失败") }
                assertEquals(replacement, store.loadConfig())

                selectBackup(activity, R.id.btnRestoreAgentBackup, uri, passphrase)
                await({ "status=${status.text}, model=${store.loadConfig().activeVlmProfile()?.model}" }) {
                    store.loadConfig() == original
                }
                assertEquals(original, store.loadConfig())
            }
        }
    }

    @Test
    fun `settings reports export verification failure when SAF readback is corrupted`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        val store = LocalAgentStore(RuntimeEnvironment.getApplication(), secrets)
        store.saveConfig(testAgentConfig(vlmModel = "private model"))
        val uri = Uri.parse("content://fixture/corrupt-backup")
        val output = ByteArrayOutputStream()
        val passphrase = "test recovery passphrase"
        AgentBackup.withIterationsForTest(TEST_KDF_ITERATIONS) {
            Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                val resolver = shadowOf(activity.contentResolver)
                resolver.registerOutputStreamSupplier(uri) { output }
                resolver.registerInputStreamSupplier(uri) { "{broken".byteInputStream() }
                val status = activity.findViewById<TextView>(R.id.tvConfigStatus)

                selectBackup(activity, R.id.btnExportAgentBackup, uri, passphrase)
                await({ "status=${status.text}" }) { status.text.contains("导出或回读验证失败") }
            }
        }
    }

    private fun selectBackup(activity: AgentSettingsActivity, button: Int, uri: Uri, passphrase: String) {
        activity.findViewById<Button>(button).performClick()
        val shadow = shadowOf(activity)
        val launch = shadow.nextStartedActivityForResult
        shadow.receiveResult(launch.intent, Activity.RESULT_OK, Intent().setData(uri))
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        checkNotNull(dialog.window?.decorView?.findInput()).setText(passphrase)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
    }

    private fun View.findInput(): EditText? =
        this as? EditText ?: (this as? ViewGroup)?.children?.firstNotNullOfOrNull { it.findInput() }

    private fun await(describe: () -> String = { "" }, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!predicate() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("等待条件超时: ${describe()}", predicate())
    }

    private companion object {
        const val TEST_KDF_ITERATIONS = 1_000
    }
}
