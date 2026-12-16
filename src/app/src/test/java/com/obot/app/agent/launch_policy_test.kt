package com.obot.app.agent

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** t0231：深链协议/接收方统一围栏、启动精确解析与落地回读。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class LaunchPolicyTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun registerUriHandler(uri: String, packageName: String, className: String) {
        val manager = shadowOf(app.packageManager)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
        val info = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                this.packageName = packageName
                name = className
            }
            isDefault = true
        }
        manager.addResolveInfoForIntent(intent, info)
    }

    private fun installLauncher(packageName: String) {
        val pm = shadowOf(app.packageManager)
        val component = ComponentName(packageName, "$packageName.MainActivity")
        pm.addActivityIfNotPresent(component)
        pm.addIntentFilterForActivity(
            component,
            IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) },
        )
    }

    @Test
    fun `dangerous schemes are denied in every mode while benign schemes follow scope receiver rules`() {
        listOf(
            "file:///data/local/tmp/a",
            "content://com.example.provider/x",
            "intent://x#Intent;scheme=obot;end",
            "javascript:alert(1)",
            "tel:10086",
        ).forEach { uri ->
            listOf(AgentScopeMode.DAILY, AgentScopeMode.DEV_TEST).forEach { mode ->
                val result = LaunchUriPolicy.resolve(app, uri, mode)
                assertTrue("$uri/$mode 应拒绝，实际 $result", result is UriTargetResolution.Denied)
            }
        }

        registerUriHandler("https://example.com", "com.example.browser", "com.example.browser.BrowserActivity")
        assertTrue(LaunchUriPolicy.resolve(app, "https://example.com", AgentScopeMode.DAILY) is UriTargetResolution.Allowed)
        val devWeb = LaunchUriPolicy.resolve(app, "https://example.com", AgentScopeMode.DEV_TEST)
        assertTrue(devWeb is UriTargetResolution.Denied)
        assertTrue((devWeb as UriTargetResolution.Denied).reason.contains("禁止打开网页"))

        registerUriHandler("obot-test://tabs", AgentPackages.TEST_APP, "${AgentPackages.TEST_APP}.TestHomeActivity")
        val devTest = LaunchUriPolicy.resolve(app, "obot-test://tabs", AgentScopeMode.DEV_TEST)
        assertTrue(devTest is UriTargetResolution.Allowed)
        assertEquals(AgentPackages.TEST_APP, (devTest as UriTargetResolution.Allowed).receiverPackage)
        assertEquals(
            "${AgentPackages.TEST_APP}.TestHomeActivity",
            devTest.intent.component?.className,
        )
        assertTrue(LaunchUriPolicy.resolve(app, "obot-test://tabs", AgentScopeMode.DAILY) is UriTargetResolution.Allowed)

        registerUriHandler("obot://wake", AgentPackages.SELF_APP, "${AgentPackages.SELF_APP}.ui.MainActivity")
        assertTrue(LaunchUriPolicy.resolve(app, "obot://wake", AgentScopeMode.DEV_TEST) is UriTargetResolution.Allowed)
    }

    @Test
    fun `dev test rejects third party deep links and resolver chooser escape`() {
        registerUriHandler("alipays://platformapi/startapp", "com.example.alipay", "com.example.alipay.PayActivity")
        val thirdParty = LaunchUriPolicy.resolve(app, "alipays://platformapi/startapp", AgentScopeMode.DEV_TEST)
        assertTrue(thirdParty is UriTargetResolution.Denied)
        assertTrue((thirdParty as UriTargetResolution.Denied).reason.contains("接收应用不在当前作用域允许范围"))
        assertTrue(
            LaunchUriPolicy.resolve(app, "alipays://platformapi/startapp", AgentScopeMode.DAILY) is UriTargetResolution.Allowed,
        )

        registerUriHandler("obot-test://ambiguous", "android", "com.android.internal.app.ResolverActivity")
        val resolver = LaunchUriPolicy.resolve(app, "obot-test://ambiguous", AgentScopeMode.DEV_TEST)
        assertTrue(resolver is UriTargetResolution.Denied)
        assertTrue((resolver as UriTargetResolution.Denied).reason.contains("选择器"))

        registerUriHandler("unknown-scheme://nothing", "android", "com.android.internal.app.ChooserActivity")
        assertTrue(
            LaunchUriPolicy.resolve(app, "unknown-scheme://nothing", AgentScopeMode.DEV_TEST) is UriTargetResolution.Denied,
        )
        // DAILY 多接收方/系统选择器场景显式选定一个具体允许组件，不再被一律拒绝。
        registerUriHandler("unknown-scheme://nothing", "com.example.picker", "com.example.picker.PickerActivity")
        val dailyChooser = LaunchUriPolicy.resolve(app, "unknown-scheme://nothing", AgentScopeMode.DAILY)
        assertTrue(dailyChooser.toString(), dailyChooser is UriTargetResolution.Allowed)
        assertEquals(
            "com.example.picker",
            (dailyChooser as UriTargetResolution.Allowed).intent.component?.packageName,
        )

        val missing = LaunchUriPolicy.resolve(app, "obot-test://no-handler", AgentScopeMode.DEV_TEST)
        assertTrue(missing is UriTargetResolution.Unresolved)
    }

    @Test
    fun `launch target verifies actual foreground and reports mismatch package honestly`() {
        registerUriHandler("https://example.com/page", "com.example.browser", "com.example.browser.BrowserActivity")
        val shadowApp = shadowOf(app)
        while (shadowApp.nextStartedActivity != null) Unit

        val mismatch = launchTarget(
            context = app,
            target = "https://example.com/page",
            scopeMode = AgentScopeMode.DAILY,
            foregroundProvider = { "android" },
            sleeper = { },
            timeoutMs = 0L,
        )
        assertTrue(mismatch is LaunchOutcome.Failed)
        mismatch as LaunchOutcome.Failed
        assertEquals("android", mismatch.foregroundPackage)
        assertTrue(mismatch.reason.contains("com.example.browser"))
        assertTrue(mismatch.reason.contains("android"))
        val started = shadowApp.nextStartedActivity
        assertNotNull(started)
        assertEquals("com.example.browser", started.component?.packageName)

        registerUriHandler("https://example.com/ok", "com.example.browser", "com.example.browser.BrowserActivity")
        var reads = 0
        val success = launchTarget(
            context = app,
            target = "https://example.com/ok",
            scopeMode = AgentScopeMode.DAILY,
            foregroundProvider = { if (++reads >= 2) "com.example.browser" else "com.obot.testapp" },
            sleeper = { },
        )
        assertTrue(success.toString(), success is LaunchOutcome.Launched)
        assertEquals("com.example.browser", (success as LaunchOutcome.Launched).foregroundPackage)
        assertTrue(reads >= 2)
    }

    @Test
    fun `launch target resolves packages strictly and separates fence blocks from missing apps`() {
        installLauncher(AgentPackages.TEST_APP)
        val shadowApp = shadowOf(app)

        val missing = launchTarget(
            context = app,
            target = "com.does.not.exist.xyz",
            scopeMode = AgentScopeMode.DAILY,
            foregroundProvider = { AgentPackages.TEST_APP },
            sleeper = { },
            timeoutMs = 0L,
        )
        assertTrue(missing.toString(), missing is LaunchOutcome.Failed)
        assertTrue((missing as LaunchOutcome.Failed).reason.contains("com.does.not.exist.xyz"))
        assertTrue("未安装不得启动任何 Activity", shadowApp.nextStartedActivity == null)

        installLauncher("com.tencent.mm")
        val blocked = launchTarget(
            context = app,
            target = "com.tencent.mm",
            scopeMode = AgentScopeMode.DEV_TEST,
            foregroundProvider = { AgentPackages.TEST_APP },
            sleeper = { },
            timeoutMs = 0L,
        )
        assertTrue(blocked.toString(), blocked is LaunchOutcome.Blocked)
        assertTrue("围栏拒绝不得启动 Activity", shadowApp.nextStartedActivity == null)

        val allowed = launchTarget(
            context = app,
            target = AgentPackages.TEST_APP,
            scopeMode = AgentScopeMode.DEV_TEST,
            foregroundProvider = { AgentPackages.TEST_APP },
            sleeper = { },
            timeoutMs = 1_000L,
        )
        assertTrue(allowed.toString(), allowed is LaunchOutcome.Launched)
        assertEquals(
            AgentPackages.TEST_APP,
            shadowApp.nextStartedActivity?.component?.packageName,
        )
    }

    @Test
    fun `launch foreground wait aborts on stop and interrupted sleeper`() {
        val stop = HardStopController()
        stop.trigger()
        val stopped = awaitLaunchForeground(
            expectedPackage = "com.obot.testapp",
            foregroundProvider = { "com.obot.testapp" },
            sleeper = { },
            stop = stop,
        )
        assertEquals(LaunchOutcome.Aborted, stopped)

        var sleeps = 0
        val interrupted = awaitLaunchForeground(
            expectedPackage = "com.obot.testapp",
            foregroundProvider = { "com.example.other" },
            sleeper = {
                sleeps++
                throw InterruptedException("interrupted")
            },
            timeoutMs = 5_000L,
        )
        assertEquals(LaunchOutcome.Aborted, interrupted)
        assertEquals(1, sleeps)
        assertTrue("中断标记须恢复", Thread.currentThread().isInterrupted)
        Thread.interrupted()
    }

    @Test
    fun `explicit package format never fuzzy matches unrelated installed apps while labels stay usable`() {
        val installed = listOf(
            "com.meizu.notepaper" to "便签",
            "com.sankuai.meituan" to "美团",
            "com.tencent.mm" to "微信",
            "com.example.notes" to "笔记",
        )
        assertEquals(null, InstalledAppResolver.resolveCandidatePackage("com.does.not.exist.xyz", installed))
        assertEquals(null, InstalledAppResolver.resolveCandidatePackage("com.unknown.app", installed))
        assertEquals("com.sankuai.meituan", InstalledAppResolver.resolveCandidatePackage("美团", installed))
        assertEquals("com.tencent.mm", InstalledAppResolver.resolveCandidatePackage("微信", installed))
        // 唯一应用名子串仍受控可用；模糊多命中不猜首项。
        assertEquals("com.example.notes", InstalledAppResolver.resolveCandidatePackage("笔记", installed))
        assertEquals(null, InstalledAppResolver.resolveCandidatePackage("不存在的应用", installed))
        // 两个标签都包含「测试」时不得任选其一。
        assertEquals(
            null,
            InstalledAppResolver.resolveCandidatePackage(
                "测试",
                listOf("com.example.test1" to "测试工具一", "com.example.test2" to "测试工具二"),
            ),
        )
    }

    @Test
    fun `actuator maps blocked and missing launch outcomes to typed codes and foreground package`() {
        fun actuator(outcome: LaunchOutcome): PeripheralActuator = PeripheralActuator(
            clientProvider = { null },
            pointerProvider = { null },
            textRouterProvider = { null },
            launcher = { outcome },
            stop = HardStopController(),
            sleeper = { },
        )

        val ok = actuator(LaunchOutcome.Launched(AgentPackages.TEST_APP))
            .execute(AgentAction.Launch(AgentPackages.TEST_APP))
        assertTrue(ok.ok)
        assertEquals(AgentPackages.TEST_APP, ok.foregroundPackage)
        assertTrue(ok.reason.contains(AgentPackages.TEST_APP))

        val blocked = actuator(LaunchOutcome.Blocked("开发测试模式禁止启动非白名单应用：com.tencent.mm"))
            .execute(AgentAction.Launch("com.tencent.mm"))
        assertFalse(blocked.ok)
        assertEquals(ActionErrorCode.RISK_BLOCKED, blocked.error?.code)
        assertFalse(blocked.error?.retryable ?: true)

        val failed = actuator(LaunchOutcome.Failed("已发出启动请求，但前台未进入目标应用 X（当前前台：android）", "android"))
            .execute(AgentAction.Launch("com.obot.testapp"))
        assertFalse(failed.ok)
        assertEquals(ActionErrorCode.LAUNCH_FAILED, failed.error?.code)
        assertEquals("android", failed.foregroundPackage)
        assertTrue(failed.reason.contains("android"))
    }
}
