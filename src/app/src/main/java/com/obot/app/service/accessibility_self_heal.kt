package com.obot.app.service

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings

internal data class AccessibilitySnapshot(
    val serviceBound: Boolean,
    val enabledServices: String?,
    val hasWriteSecureSettings: Boolean,
    val notificationsEnabled: Boolean
)

internal enum class SelfHealAction { NONE, REBIND, SHOW_GUIDANCE }

internal data class SelfHealDecision(val action: SelfHealAction, val reason: String)

internal object AccessibilitySelfHeal {
    fun componentName(context: Context): String =
        ComponentName(context, ObotAccessibilityService::class.java).flattenToString()

    fun isRegistered(enabledServices: String?, component: String): Boolean {
        if (enabledServices.isNullOrBlank()) return false
        return enabledServices.split(':').any { it.equals(component, ignoreCase = true) }
    }

    fun decide(snapshot: AccessibilitySnapshot, component: String): SelfHealDecision {
        if (snapshot.serviceBound) {
            return SelfHealDecision(SelfHealAction.NONE, "无障碍服务已绑定")
        }
        val registered = isRegistered(snapshot.enabledServices, component)
        return when {
            snapshot.hasWriteSecureSettings -> SelfHealDecision(
                SelfHealAction.REBIND,
                if (registered) {
                    "已持有 WRITE_SECURE_SETTINGS，刷新启用列表并重绑无障碍服务"
                } else {
                    "已持有 WRITE_SECURE_SETTINGS，将重新写入启用列表并恢复无障碍服务"
                },
            )
            registered -> SelfHealDecision(
                SelfHealAction.SHOW_GUIDANCE,
                "无障碍已登记但服务未绑定，请在系统设置中关闭再开启一次"
            )
            else -> SelfHealDecision(
                SelfHealAction.SHOW_GUIDANCE,
                "无障碍服务未启用，请在系统设置中开启欧宝"
            )
        }
    }

    fun applyRebind(context: Context, component: String) {
        val key = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        val current = Settings.Secure.getString(context.contentResolver, key)
        val entries = current?.split(':')?.filter { it.isNotBlank() }?.toMutableList()
            ?: mutableListOf()
        val registered = entries.any { it.equals(component, ignoreCase = true) }
        if (registered) {
            // 已登记但实例未绑定时写入相同值不会触发系统重绑；先移除再恢复强制刷新。
            val without = entries.filterNot { it.equals(component, ignoreCase = true) }
            Settings.Secure.putString(context.contentResolver, key, without.joinToString(":"))
        } else {
            entries.add(component)
        }
        Settings.Secure.putString(context.contentResolver, key, entries.joinToString(":"))
    }

    fun snapshot(context: Context, enabledServices: String?): AccessibilitySnapshot = AccessibilitySnapshot(
        serviceBound = ObotAccessibilityService.instance != null,
        enabledServices = enabledServices,
        hasWriteSecureSettings = context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED,
        notificationsEnabled = SharingNotification(context).isEnabled()
    )
}

internal object SelfHealRetryPolicy {
    const val MAX_ATTEMPTS = 3
    const val COOLDOWN_MS = 60_000L

    fun allow(attemptCount: Int, elapsedMs: Long): Boolean =
        attemptCount < MAX_ATTEMPTS || elapsedMs >= COOLDOWN_MS
}
