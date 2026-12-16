package com.obot.app.ui

import android.app.Activity
import com.obot.app.service.AccessibilitySelfHeal
import com.obot.app.service.AccessibilitySnapshot
import com.obot.app.service.SelfHealAction
import com.obot.app.service.SelfHealDecision

internal data class AccessibilityRecoveryDisplay(
    val bound: Boolean,
    val registered: Boolean,
    val canOneClickRebind: Boolean,
    val statusText: String,
    val actionText: String,
    val blockerActionText: String,
)

/**
 * 极简面板与全功能设置页共用的无障碍状态文案与就地恢复执行器：
 * 按真实登记态区分「已登记未绑定」与「未开启」，持有 `WRITE_SECURE_SETTINGS` 时触发重绑，
 * 否则携带高亮组件 Extra 跳转系统无障碍设置页。
 */
internal object AccessibilityRecoveryUi {
    fun describe(
        snapshot: AccessibilitySnapshot,
        component: String,
        decision: SelfHealDecision = AccessibilitySelfHeal.decide(snapshot, component),
    ): AccessibilityRecoveryDisplay {
        val registered = AccessibilitySelfHeal.isRegistered(snapshot.enabledServices, component)
        val canRebind = !snapshot.serviceBound && decision.action == SelfHealAction.REBIND
        val (statusText, actionText, blockerActionText) = when {
            snapshot.serviceBound -> Triple(
                "已开启并绑定，取屏待命可用",
                "已开启",
                "已开启",
            )
            canRebind && registered -> Triple(
                "已登记但未绑定：可一键自愈重绑",
                "一键自愈",
                "一键恢复无障碍",
            )
            canRebind -> Triple(
                "未开启：去系统设置开启无障碍",
                "去授权",
                "去授权",
            )
            registered -> Triple(
                "已登记但未绑定：请在系统设置中关闭再开启一次",
                "去系统设置重开一次",
                "去系统设置重开无障碍",
            )
            else -> Triple(
                "未开启：系统设置 → 辅助功能/无障碍 → 欧宝",
                "去授权",
                "去授权",
            )
        }
        return AccessibilityRecoveryDisplay(
            bound = snapshot.serviceBound,
            registered = registered,
            canOneClickRebind = canRebind,
            statusText = statusText,
            actionText = actionText,
            blockerActionText = blockerActionText,
        )
    }

    fun recover(
        activity: Activity,
        snapshot: AccessibilitySnapshot,
        decisionProvider: ((AccessibilitySnapshot, String) -> SelfHealDecision)? = null,
        rebindRunner: (android.content.Context, String) -> Unit = AccessibilitySelfHeal::applyRebind,
    ): String {
        if (snapshot.serviceBound) return "无障碍服务已绑定"
        val component = AccessibilitySelfHeal.componentName(activity)
        val decision = decisionProvider?.invoke(snapshot, component)
            ?: AccessibilitySelfHeal.decide(snapshot, component)
        // 从未登记过（首次授权）不走静默写回：直接去系统设置开启；登记后掉绑才允许一键重绑。
        if (!AccessibilitySelfHeal.isRegistered(snapshot.enabledServices, component)) {
            ReadinessNavigator.launchWithFallback(
                activity,
                ReadinessNavigator.buildAccessibilitySettingsIntents(activity.packageName),
                "无法直达无障碍页面，已打开系统设置。",
            )
            return "已打开系统无障碍设置，请开启欧宝服务"
        }
        if (decision.action == SelfHealAction.REBIND) {
            val result = runCatching { rebindRunner(activity, component) }
            if (result.isSuccess) {
                return "已刷新无障碍启用列表并触发重绑，等待系统重新连接…"
            }
            val fallbackHint = ReadinessNavigator.launchWithFallback(
                activity,
                ReadinessNavigator.buildAccessibilitySettingsIntents(activity.packageName),
                "无法直达无障碍页面，已打开系统设置。",
            )
            return if (fallbackHint != null) {
                "无障碍一键自愈受系统限制：$fallbackHint"
            } else {
                "无障碍一键自愈受系统限制，正引导前往无障碍设置手动开启"
            }
        }
        ReadinessNavigator.launchWithFallback(
            activity,
            ReadinessNavigator.buildAccessibilitySettingsIntents(activity.packageName),
            "无法直达无障碍页面，已打开系统设置。",
        )
        return decision.reason
    }
}
