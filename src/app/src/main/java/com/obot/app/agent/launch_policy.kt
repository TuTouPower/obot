package com.obot.app.agent

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri

/** 统一启动/深链结果：区分作用域围栏拒绝、未安装/未落位失败与已确认落位。 */
internal sealed interface LaunchOutcome {
    data class Launched(val foregroundPackage: String) : LaunchOutcome
    data class Blocked(val reason: String) : LaunchOutcome
    data class Failed(val reason: String, val foregroundPackage: String? = null) : LaunchOutcome
    data object Aborted : LaunchOutcome
}

/** 深链目标解析结果：Denied 对应 403 协议/作用域拒绝，Unresolved 对应无可用接收应用。 */
internal sealed interface UriTargetResolution {
    data class Allowed(val intent: Intent, val receiverPackage: String) : UriTargetResolution
    data class Denied(val reason: String) : UriTargetResolution
    data class Unresolved(val reason: String) : UriTargetResolution
}

/**
 * 全入口共享的深链协议与接收应用校验（t0231）。
 *
 * - 危险协议在所有模式下均拒绝；
 * - `http`/`https` 仅 `DAILY` 放行，`DEV_TEST` 阻断第三方浏览器逃逸；
 * - 自定义方案按实际解析出的接收包做作用域围栏校验，并拒绝系统选择器/ResolverActivity 接管。
 */
internal object LaunchUriPolicy {
    private val SCHEME = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):")
    private val DANGEROUS_SCHEMES = setOf(
        "file", "content", "intent", "javascript", "tel", "sms", "data", "about",
        "blob", "jar", "vbscript", "view-source",
    )

    fun isUriLike(raw: String): Boolean = SCHEME.containsMatchIn(raw.trim())

    fun schemeOf(raw: String): String? = SCHEME.find(raw.trim())?.groupValues?.get(1)?.lowercase()

    fun isDangerousScheme(scheme: String?): Boolean = scheme != null && scheme in DANGEROUS_SCHEMES

    fun resolve(
        context: Context,
        raw: String,
        scopeMode: AgentScopeMode,
    ): UriTargetResolution {
        val clean = raw.trim()
        if (clean.isEmpty()) return UriTargetResolution.Denied("URL 不能为空")
        val scheme = schemeOf(clean)
            ?: return UriTargetResolution.Denied("URL 格式无效：缺少协议")
        if (scheme in DANGEROUS_SCHEMES) {
            return UriTargetResolution.Denied("危险协议已拦截：$scheme")
        }
        if (scheme == "http" || scheme == "https") {
            if (scopeMode != AgentScopeMode.DAILY) {
                return UriTargetResolution.Denied("开发测试模式禁止打开网页：$scheme")
            }
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(clean))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val resolved = runCatching {
            context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
        }.getOrNull() ?: return UriTargetResolution.Unresolved("没有可打开目标深链的应用")
        val activity = if (isSystemChooser(resolved)) {
            if (scopeMode != AgentScopeMode.DAILY) {
                return UriTargetResolution.Denied("目标深链落到系统选择器（${resolved.name}），已拒绝逃逸")
            }
            // DAILY 下多个浏览器/接收方无默认时显式选定一个允许的具体组件，绕开选择器。
            runCatching {
                context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }.getOrNull().orEmpty().asSequence()
                .mapNotNull { it.activityInfo }
                .firstOrNull { candidate ->
                    !isSystemChooser(candidate) &&
                        candidate.packageName.orEmpty().isNotBlank() &&
                        AgentPackages.isPackageAllowed(candidate.packageName, scopeMode)
                }
                ?: return UriTargetResolution.Unresolved("没有可打开目标深链的应用")
        } else {
            resolved
        }
        val receiverPackage = activity.packageName.orEmpty()
        if (receiverPackage.isBlank()) return UriTargetResolution.Unresolved("没有可打开目标深链的应用")
        if (!AgentPackages.isPackageAllowed(receiverPackage, scopeMode)) {
            return UriTargetResolution.Denied("接收应用不在当前作用域允许范围：$receiverPackage")
        }
        intent.setClassName(receiverPackage, activity.name)
        return UriTargetResolution.Allowed(intent, receiverPackage)
    }

    private fun isSystemChooser(activity: ActivityInfo): Boolean {
        val name = activity.name.orEmpty()
        val pkg = activity.packageName.orEmpty()
        return pkg == "android" ||
            name.endsWith(".ResolverActivity") ||
            name.endsWith(".ChooserActivity") ||
            name.contains("ResolverActivity")
    }
}

/** 启动请求发出后回读前台，只有真正进入期望包名才算成功。 */
internal fun awaitLaunchForeground(
    expectedPackage: String,
    foregroundProvider: () -> String?,
    sleeper: (Long) -> Unit = { Thread.sleep(it) },
    stop: HardStopController? = null,
    timeoutMs: Long = 1_200L,
    pollMs: Long = 100L,
): LaunchOutcome {
    val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L
    var actual: String?
    while (true) {
        if (stop?.isStopped() == true) return LaunchOutcome.Aborted
        actual = runCatching { foregroundProvider() }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        if (actual == expectedPackage) return LaunchOutcome.Launched(expectedPackage)
        val remainingNanos = deadline - System.nanoTime()
        if (remainingNanos <= 0L) break
        val remainingMs = (remainingNanos / 1_000_000L).coerceAtLeast(1L)
        try {
            sleeper(minOf(pollMs.coerceAtLeast(1L), remainingMs))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return LaunchOutcome.Aborted
        }
    }
    val actualText = actual ?: "未知"
    return LaunchOutcome.Failed(
        reason = "已发出启动请求，但前台未进入目标应用 $expectedPackage（当前前台：$actualText）",
        foregroundPackage = actual,
    )
}

internal fun launchResolvedUri(
    context: Context,
    resolution: UriTargetResolution.Allowed,
    foregroundProvider: () -> String?,
    sleeper: (Long) -> Unit = { Thread.sleep(it) },
    stop: HardStopController? = null,
    timeoutMs: Long = 1_200L,
    pollMs: Long = 100L,
): LaunchOutcome {
    val started = runCatching { context.startActivity(resolution.intent) }.isSuccess
    if (!started) {
        return LaunchOutcome.Failed("无法打开目标深链：${resolution.receiverPackage}")
    }
    return awaitLaunchForeground(
        expectedPackage = resolution.receiverPackage,
        foregroundProvider = foregroundProvider,
        sleeper = sleeper,
        stop = stop,
        timeoutMs = timeoutMs,
        pollMs = pollMs,
    )
}

/**
 * 统一目标启动：深链走 [LaunchUriPolicy]，包名/应用名走 [InstalledAppResolver]，
 * 启动后必须回读确认真实前台包名；围栏拒绝与未安装/未落位失败使用不同类型化结果。
 */
internal fun launchTarget(
    context: Context,
    target: String,
    scopeMode: AgentScopeMode,
    foregroundProvider: () -> String?,
    sleeper: (Long) -> Unit = { Thread.sleep(it) },
    stop: HardStopController? = null,
    timeoutMs: Long = 1_200L,
    pollMs: Long = 100L,
): LaunchOutcome {
    val clean = target.trim()
    if (clean.isEmpty()) return LaunchOutcome.Failed("启动应用缺少目标包名或名称")
    if (LaunchUriPolicy.isUriLike(clean)) {
        return when (val resolution = LaunchUriPolicy.resolve(context, clean, scopeMode)) {
            is UriTargetResolution.Denied -> LaunchOutcome.Blocked(resolution.reason)
            is UriTargetResolution.Unresolved -> LaunchOutcome.Failed(resolution.reason)
            is UriTargetResolution.Allowed -> launchResolvedUri(
                context = context,
                resolution = resolution,
                foregroundProvider = foregroundProvider,
                sleeper = sleeper,
                stop = stop,
                timeoutMs = timeoutMs,
                pollMs = pollMs,
            )
        }
    }
    val packageName = InstalledAppResolver.resolvePackage(context, clean)
        ?: return LaunchOutcome.Failed(
            "无法打开目标应用：$clean（未安装或无法解析，请核对包名，或改用已安装应用的中文名）",
        )
    if (!AgentPackages.isPackageAllowed(packageName, scopeMode)) {
        return LaunchOutcome.Blocked("开发测试模式禁止启动非白名单应用：$packageName")
    }
    val intent = runCatching { context.packageManager.getLaunchIntentForPackage(packageName) }.getOrNull()
        ?: return LaunchOutcome.Failed("无法打开目标应用：$packageName（没有可启动界面）")
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val started = runCatching { context.startActivity(intent) }.isSuccess
    if (!started) return LaunchOutcome.Failed("无法打开目标应用：$packageName")
    return awaitLaunchForeground(
        expectedPackage = packageName,
        foregroundProvider = foregroundProvider,
        sleeper = sleeper,
        stop = stop,
        timeoutMs = timeoutMs,
        pollMs = pollMs,
    )
}
