package com.obot.app.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** t0180 按需授权承载页：授予即结束，永久拒绝转应用详情设置。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PermissionRequestActivityTest {
    private fun intentWith(permissions: Array<String>): Intent =
        Intent(RuntimeEnvironment.getApplication(), PermissionRequestActivity::class.java)
            .putExtra(PermissionRequestActivity.EXTRA_PERMISSIONS, permissions)

    @Test
    fun `already granted permissions finish without requesting`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        val controller = Robolectric.buildActivity(
            PermissionRequestActivity::class.java,
            intentWith(arrayOf(Manifest.permission.READ_MEDIA_IMAGES)),
        ).create()
        assertTrue(controller.get().isFinishing)
        controller.destroy()
    }

    @Test
    fun `record audio callback denial surfaces standby guidance notification`() {
        val app = RuntimeEnvironment.getApplication()
        com.obot.app.agent.StandaloneAgentHost.lastAppContext = app
        val intent = intentWith(arrayOf(Manifest.permission.RECORD_AUDIO))
            .putExtra(PermissionRequestActivity.EXTRA_CALLBACK_RECORD_PERMISSION, true)
        val controller = Robolectric.buildActivity(PermissionRequestActivity::class.java, intent).create()
        val activity = controller.get()
        activity.onRequestPermissionsResult(
            PermissionRequestActivity.REQUEST_CODE,
            arrayOf(Manifest.permission.RECORD_AUDIO),
            intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED),
        )
        assertTrue(activity.isFinishing)
        val manager = app.getSystemService(NotificationManager::class.java)
        val notification = shadowOf(manager).getNotification(1301)
        assertNotNull("拒绝录音且带回调时待命态须给出可见拒绝引导", notification)
        assertEquals(
            "录音权限被拒绝",
            notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString(),
        )
        controller.destroy()
    }

    @Test
    fun `record audio callback already granted finishes without denied guidance`() {
        val app = RuntimeEnvironment.getApplication()
        com.obot.app.agent.StandaloneAgentHost.lastAppContext = app
        // 预投递待命权限通知：已授回调须经宿主清掉它（补开收音组合路径的宿主回执面）。
        com.obot.app.voice.VoiceNotice.showPermissionRequest(app)
        val manager = app.getSystemService(NotificationManager::class.java)
        assertNotNull(shadowOf(manager).getNotification(1301))
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val intent = intentWith(arrayOf(Manifest.permission.RECORD_AUDIO))
            .putExtra(PermissionRequestActivity.EXTRA_CALLBACK_RECORD_PERMISSION, true)
        val controller = Robolectric.buildActivity(PermissionRequestActivity::class.java, intent).create()
        assertTrue(controller.get().isFinishing)
        assertEquals(null, shadowOf(manager).getNotification(1301))
        controller.destroy()
    }

    @Test
    fun `granted callback finishes without opening app settings`() {
        val controller = Robolectric.buildActivity(
            PermissionRequestActivity::class.java,
            intentWith(arrayOf(Manifest.permission.READ_MEDIA_IMAGES)),
        ).create()
        val activity = controller.get()
        activity.onRequestPermissionsResult(
            PermissionRequestActivity.REQUEST_CODE,
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES),
            intArrayOf(android.content.pm.PackageManager.PERMISSION_GRANTED),
        )
        assertTrue(activity.isFinishing)
        val actions = mutableListOf<String?>()
        repeat(3) {
            val intent = shadowOf(activity).nextStartedActivity ?: return@repeat
            actions += intent.action
        }
        assertTrue(actions.none { it == Settings.ACTION_APPLICATION_DETAILS_SETTINGS })
        controller.destroy()
    }

    @Test
    fun `denial settings decision covers rationale branches`() {
        assertFalse(PermissionRequestActivity.shouldOpenSettingsAfterDenial(emptyList()) { true })
        assertFalse(PermissionRequestActivity.shouldOpenSettingsAfterDenial(listOf("p")) { true })
        assertTrue(PermissionRequestActivity.shouldOpenSettingsAfterDenial(listOf("p")) { false })
        assertTrue(
            PermissionRequestActivity.shouldOpenSettingsAfterDenial(listOf("a", "b")) { it == "a" },
        )
    }

    @Test
    fun `denied permanently opens app details settings then finishes`() {
        val controller = Robolectric.buildActivity(
            PermissionRequestActivity::class.java,
            intentWith(arrayOf(Manifest.permission.READ_MEDIA_IMAGES)),
        ).create()
        val activity = controller.get()
        val requested = shadowOf(activity).lastRequestedPermission?.requestedPermissions?.toList().orEmpty()
        assertTrue(requested.contains(Manifest.permission.READ_MEDIA_IMAGES))
        // 模拟系统回投拒绝结果（Robolectric 只记录请求意图，不自动投递回调）。
        activity.onRequestPermissionsResult(
            PermissionRequestActivity.REQUEST_CODE,
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES),
            intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED),
        )
        shadowOf(Looper.getMainLooper()).idle()
        val actions = mutableListOf<String?>()
        repeat(3) {
            val intent = shadowOf(activity).nextStartedActivity ?: return@repeat
            actions += intent.action
        }
        assertTrue(actions.contains(Settings.ACTION_APPLICATION_DETAILS_SETTINGS))
        assertTrue(activity.isFinishing)
        controller.destroy()
    }
}
