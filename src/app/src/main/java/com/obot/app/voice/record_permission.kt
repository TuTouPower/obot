package com.obot.app.voice

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.obot.app.ui.MainActivity

/**
 * 待命态可见反馈：主界面不可见时用通知承载录音权限引导与语音收音状态。
 * 权限通知携带 PendingIntent，可直接在通知栏完成授权或回到 App。
 */
internal object VoiceNotice {
    private const val CHANNEL = "voice_standby_notice"
    private const val PERMISSION_ID = 1301
    private const val STATUS_ID = 1302

    private fun manager(context: Context): NotificationManager =
        context.getSystemService(NotificationManager::class.java)

    private fun ensureChannel(context: Context) {
        manager(context).createNotificationChannel(
            NotificationChannel(CHANNEL, "语音收音与录音权限", NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    private fun permissionIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        com.obot.app.ui.PermissionRequestActivity.recordAudioIntent(context),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun settingsIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        1,
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", context.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun openAppIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        2,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun builder(context: Context): Notification.Builder =
        Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setAutoCancel(true)

    /** 首次触发手机麦：通知携带一键授权入口，即使直接拉起 Activity 被系统拦截也能完成授权。 */
    fun showPermissionRequest(context: Context) {
        runCatching {
            ensureChannel(context)
            manager(context).notify(
                PERMISSION_ID,
                builder(context)
                    .setContentTitle("手机麦克风收音待授权")
                    .setContentText("点按「允许录音权限」后再次短按 BOOT 或点击 🎙️")
                    .setContentIntent(permissionIntent(context))
                    .addAction(Notification.Action.Builder(null, "允许录音权限", permissionIntent(context)).build())
                    .build(),
            )
        }
    }

    fun showPermissionDenied(context: Context) {
        runCatching {
            ensureChannel(context)
            manager(context).notify(
                PERMISSION_ID,
                builder(context)
                    .setContentTitle("录音权限被拒绝")
                    .setContentText("打字与外设点按不受影响；可在系统设置中允许麦克风权限后重试")
                    .setContentIntent(openAppIntent(context))
                    .addAction(Notification.Action.Builder(null, "去系统设置允许", settingsIntent(context)).build())
                    .build(),
            )
        }
    }

    fun clearPermission(context: Context) {
        runCatching { manager(context).cancel(PERMISSION_ID) }
    }

    /** 主界面不可见时的语音状态与失败引导兜底，避免触发路径静默失败。 */
    fun showStatus(context: Context, message: String) {
        if (message.isBlank()) return
        runCatching {
            ensureChannel(context)
            manager(context).notify(
                STATUS_ID,
                builder(context)
                    .setContentTitle("欧宝语音收音")
                    .setContentText(message)
                    .setContentIntent(openAppIntent(context))
                    .build(),
            )
        }
    }

    fun clearStatus(context: Context) {
        runCatching { manager(context).cancel(STATUS_ID) }
    }
}
