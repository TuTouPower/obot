package com.obot.app.agent

internal object AgentPackages {
    const val SELF_APP = "com.obot.app"
    const val TEST_APP = "com.obot.testapp"
    const val TEST_HOME = "$TEST_APP/.TestHomeActivity"
    const val SETTINGS = "com.android.settings"
    const val LAUNCHER = "com.android.launcher3"
    const val SYSTEM_UI = "com.android.systemui"

    val SYSTEM_PACKAGES = setOf(
        "android", SYSTEM_UI, "com.android.documentsui", "com.google.android.documentsui",
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.android.packageinstaller", "com.google.android.packageinstaller",
        SETTINGS, LAUNCHER, "com.meizu.flyme.launcher",
    )

    val ALLOWED_PACKAGES = setOf(TEST_APP, SELF_APP) + SYSTEM_PACKAGES

    fun isAllowed(packageName: String): Boolean = packageName in ALLOWED_PACKAGES

    fun isSelfPackage(packageName: String): Boolean = packageName.trim().equals(SELF_APP, ignoreCase = true)

    fun isSelfLaunchTarget(target: String): Boolean {
        val clean = target.trim()
        return clean.equals(SELF_APP, ignoreCase = true) || clean.startsWith("obot://", ignoreCase = true)
    }

    /**
     * 双模式应用围栏：
     * - DAILY：日常使用允许操作任意非空包名（由 RiskGuard 继续守住锁屏/黑屏/密码框/高风险词）。
     * - DEV_TEST：开发测试锁定只允许系统界面与测试靶场，防止自动化测试触碰第三方账号。
     */
    fun isPackageAllowed(packageName: String, mode: AgentScopeMode): Boolean = when (mode) {
        AgentScopeMode.DAILY -> packageName.isNotBlank()
        AgentScopeMode.DEV_TEST -> isAllowed(packageName)
    }
}

internal sealed class SystemIntent {
    data class Launch(val packageName: String, val activity: String? = null) : SystemIntent()
    data class DeepLink(val uri: String) : SystemIntent()
    object Home : SystemIntent()
    object Back : SystemIntent()
}

/** Tier-0 fast path: deterministic system intents need no screenshot or coordinates. */
internal object IntentFastPath {
    private val DEEP_LINK = Regex("obot://\\S+")
    private val TEST_APP = Regex("(打开|启动|进入)(测试App|测试应用|欧宝测试)")
    private val SETTINGS = Regex("(打开|进入|去)?设置")
    private val DESKTOP = Regex("(回到|去|打开)?(桌面|主屏)")
    private val BACK = Regex("(返回|后退)")
    private val COMPOUND = Regex(".*(并|然后|接着|再|删除|支付|转账|密码).*")

    /** Only short, deterministic system commands take the fast path. */
    fun resolve(text: String): SystemIntent? {
        val value = text.trim()
        if (value.isEmpty() || COMPOUND.matches(value)) return null
        if (DEEP_LINK.matches(value)) return SystemIntent.DeepLink(value)
        if (TEST_APP.matches(value)) return SystemIntent.Launch(AgentPackages.TEST_APP, AgentPackages.TEST_HOME)
        if (SETTINGS.matches(value)) return SystemIntent.Launch(AgentPackages.SETTINGS)
        if (DESKTOP.matches(value)) return SystemIntent.Home
        if (BACK.matches(value)) return SystemIntent.Back
        return null
    }
}
