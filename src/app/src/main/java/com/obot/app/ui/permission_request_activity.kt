package com.obot.app.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * 按需授权承载 Activity（t0180 方案 A）：透明无界面，不依赖任何主界面存活。
 * 仅在调用方已向用户说明并征得同意、且经统一拉起接口触发时拉起系统运行时
 * 权限弹窗；全部授予或拒绝后即结束，永久拒绝时转应用详情设置页供恢复。
 */
class PermissionRequestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val permissions = intent.getStringArrayExtra(EXTRA_PERMISSIONS)
            ?.filter { it.isNotBlank() }
            .orEmpty()
        if (permissions.isEmpty()) {
            finish()
            return
        }
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            notifyRecordPermissionResultIfRequested(granted = true)
            finish()
            return
        }
        ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQUEST_CODE)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CODE) return
        val denied = permissions.filterIndexed { index, _ ->
            grantResults.getOrNull(index) != PackageManager.PERMISSION_GRANTED
        }
        notifyRecordPermissionResultIfRequested(
            granted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED,
        )
        if (shouldOpenSettingsAfterDenial(denied) { shouldShowRequestPermissionRationale(it) }) {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(Uri.fromParts("package", packageName, null))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
        finish()
    }

    /** 待命态手机麦懒申请复用本页承载：请求方可通过 extra 选择在结果确定时回调宿主补开收音。 */
    private fun notifyRecordPermissionResultIfRequested(granted: Boolean) {
        if (!intent.getBooleanExtra(EXTRA_CALLBACK_RECORD_PERMISSION, false)) return
        com.obot.app.agent.StandaloneAgentHost.onRecordPermissionResult(granted)
    }

    internal companion object {
        internal const val REQUEST_CODE = 4211

        /** 任一被拒权限已永久拒绝（不再展示理由）时转应用详情设置页恢复。 */
        internal fun shouldOpenSettingsAfterDenial(
            denied: List<String>,
            rationale: (String) -> Boolean,
        ): Boolean = denied.isNotEmpty() && denied.any { !rationale(it) }
        const val EXTRA_PERMISSIONS = "permissions"
        const val EXTRA_CALLBACK_RECORD_PERMISSION = "callback_record_permission"

        fun request(context: Context, permissions: List<String>): Boolean {
            if (permissions.isEmpty()) return false
            return runCatching {
                context.startActivity(
                    Intent(context, PermissionRequestActivity::class.java)
                        .putExtra(EXTRA_PERMISSIONS, permissions.toTypedArray())
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                )
                true
            }.getOrDefault(false)
        }

        /** 待命态手机麦懒申请：复用统一授权页，结果回宿主补开收音或投递拒绝引导。 */
        fun requestRecordAudio(context: Context): Boolean = runCatching {
            context.startActivity(
                Intent(context, PermissionRequestActivity::class.java)
                    .putExtra(EXTRA_PERMISSIONS, arrayOf(Manifest.permission.RECORD_AUDIO))
                    .putExtra(EXTRA_CALLBACK_RECORD_PERMISSION, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            )
            true
        }.getOrDefault(false)

        fun recordAudioIntent(context: Context): Intent =
            Intent(context, PermissionRequestActivity::class.java)
                .putExtra(EXTRA_PERMISSIONS, arrayOf(Manifest.permission.RECORD_AUDIO))
                .putExtra(EXTRA_CALLBACK_RECORD_PERMISSION, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }
}
