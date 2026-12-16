package com.obot.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import com.obot.app.agent.StandaloneAgentHost

/**
 * 持久化用户的「随身待命」与「外设自动重连」意图：
 * - 用户主动开启独立待命后记住 `auto_standby_enabled = true`，仅在用户主动点击「暂停/停止待命」时置回 `false`；
 *   系统杀后台、服务重绑或重启手机均保留该偏好以便无感恢复。
 * - 用户成功连接外设后记住 `auto_reconnect_peripheral = true`，仅在用户主动断开或解除绑定时置为手动断开。
 */
internal object AutoRecoveryPreferences {
    private const val PREFS_NAME = "obot_auto_recovery"
    private const val KEY_AUTO_STANDBY = "auto_standby_enabled"
    private const val KEY_AUTO_RECONNECT = "auto_reconnect_peripheral"
    private const val KEY_MANUAL_DISCONNECT = "manually_disconnected_peripheral"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isAutoStandbyPreferred(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_STANDBY, false)

    fun setAutoStandbyPreferred(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_STANDBY, enabled).apply()
    }

    fun isAutoReconnectPreferred(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_RECONNECT, false)

    fun isPeripheralManuallyDisconnected(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MANUAL_DISCONNECT, false)

    fun markPeripheralConnected(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_AUTO_RECONNECT, true)
            .putBoolean(KEY_MANUAL_DISCONNECT, false)
            .apply()
    }

    fun markPeripheralManuallyDisconnected(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_AUTO_RECONNECT, false)
            .putBoolean(KEY_MANUAL_DISCONNECT, true)
            .apply()
    }

    /**
     * 自动回连只按用户意图与已绑定外设判定；口令可为空（免口令链路同样允许自动回连）。
     */
    fun shouldAutoReconnectPeripheral(
        context: Context,
        hasBondedPeripheral: Boolean,
    ): Boolean {
        if (isPeripheralManuallyDisconnected(context)) return false
        if (!hasBondedPeripheral) return false
        return isAutoReconnectPreferred(context) || isAutoStandbyPreferred(context)
    }

    fun clearForTest(context: Context) {
        prefs(context).edit().clear().commit()
    }
}

/**
 * 静默自愈与后台保活协调器：
 * 在用户此前开启过独立待命的前提下，若系统解绑了无障碍服务且应用具备 WRITE_SECURE_SETTINGS，
 * 自动在后台遵循退避上限静默拉回无障碍绑定，无需打断用户跳转系统设置。
 */
internal object SeamlessRecoveryCoordinator {
    private const val RECOVERY_PREFS = "obot_recovery"
    private const val SELF_HEAL_ATTEMPTS = "self_heal_attempts"
    private const val SELF_HEAL_LAST_MS = "self_heal_last_ms"

    fun trySilentAccessibilityHeal(
        context: Context,
        rebindRunner: ((Context, String) -> Unit)? = null,
        clockElapsedMs: () -> Long = { SystemClock.elapsedRealtime() },
    ): Boolean {
        val appCtx = context.applicationContext
        if (!AutoRecoveryPreferences.isAutoStandbyPreferred(appCtx)) return false
        val component = AccessibilitySelfHeal.componentName(appCtx)
        val enabled = runCatching {
            Settings.Secure.getString(
                appCtx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
        }.getOrNull()
        val snapshot = AccessibilitySelfHeal.snapshot(appCtx, enabled)
        val decision = AccessibilitySelfHeal.decide(snapshot, component)
        if (decision.action != SelfHealAction.REBIND) return false

        val prefs = appCtx.getSharedPreferences(RECOVERY_PREFS, Context.MODE_PRIVATE)
        val attempts = prefs.getInt(SELF_HEAL_ATTEMPTS, 0)
        val lastMs = prefs.getLong(SELF_HEAL_LAST_MS, 0L)
        val nowMs = clockElapsedMs()
        if (!SelfHealRetryPolicy.allow(attempts, (nowMs - lastMs).coerceAtLeast(0L))) {
            return false
        }
        val ok = runCatching {
            (rebindRunner ?: AccessibilitySelfHeal::applyRebind)(appCtx, component)
        }.isSuccess
        if (!ok) return false
        prefs.edit()
            .putInt(SELF_HEAL_ATTEMPTS, attempts + 1)
            .putLong(SELF_HEAL_LAST_MS, nowMs)
            .apply()
        return true
    }

    fun resetSelfHealCounter(context: Context) {
        context.applicationContext
            .getSharedPreferences(RECOVERY_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(SELF_HEAL_ATTEMPTS, 0)
            .apply()
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
    }

    fun buildBatteryExemptionIntents(packageName: String): List<Intent> = listOf(
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        },
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
        },
    )
}

/** 开机或应用覆盖升级后，按已持久化的用户待命与配对意图静默拉起无障碍自愈与外设重连。 */
class BootRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action.orEmpty()
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        val appCtx = context.applicationContext
        SeamlessRecoveryCoordinator.trySilentAccessibilityHeal(appCtx)
        val service = ObotAccessibilityService.instance
        if (service != null &&
            AutoRecoveryPreferences.isAutoStandbyPreferred(appCtx) &&
            ObotAccessibilityService.state.value.standbyMode == StandbyMode.NONE
        ) {
            service.startStandaloneStandby()
        }
        StandaloneAgentHost.triggerAutoReconnectIfEligible(appCtx, reason = action)
    }
}
