package com.obot.app.api

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.service.ObotNotificationListenerService

/**
 * 授予状态探针（t0188 单一真相源）：API 运行时与权限中心 UI 共用同一实现，
 * 杜绝两端自备判定在「已启用未绑定」等瞬态窗口结论不一致。
 */
internal interface PermissionGrantProbe {
    fun isPermissionGranted(permission: String): Boolean
}

/**
 * 平台实现：特殊权限分派只此一份——
 * - `MANAGE_EXTERNAL_STORAGE` 是特殊设置页授予的 appop，动态走宿主 checker
 *   （保留既有单测注入缝，禁止构造时捕获快照），不能用 checkSelfPermission；
 * - `BIND_NOTIFICATION_LISTENER_SERVICE` 以监听服务实际连接态为准
 *   （能力可用性与通知列表门禁同源，已启用未绑定即未授予）。
 */
internal class AndroidPermissionGrantProbe(
    private val context: Context,
) : PermissionGrantProbe {

    override fun isPermissionGranted(permission: String): Boolean = when (permission) {
        // 环境探测异常按未授予兜底（旧 UI 探针同语义；真实平台该调用不抛）
        Manifest.permission.MANAGE_EXTERNAL_STORAGE ->
            runCatching { StandaloneAgentHost.externalStorageManagerChecker() }.getOrDefault(false)

        Manifest.permission.BIND_NOTIFICATION_LISTENER_SERVICE ->
            ObotNotificationListenerService.isConnected()

        else ->
            ContextCompat.checkSelfPermission(context, permission) ==
                PackageManager.PERMISSION_GRANTED
    }
}
