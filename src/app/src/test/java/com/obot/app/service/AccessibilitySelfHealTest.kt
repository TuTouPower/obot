package com.obot.app.service

import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class AccessibilitySelfHealTest {
    private val component = "com.obot.app/.service.ObotAccessibilityService"

    @Test
    fun `bound service needs no heal`() {
        val decision = AccessibilitySelfHeal.decide(snapshot(bound = true), component)
        assertEquals(SelfHealAction.NONE, decision.action)
    }

    // 原 `notifications disabled shows guidance before any rebind` 断言未开通知即阻断 WRITE_SECURE_SETTINGS 自愈，
    // 随 t0179（通知不硬卡待命与运行）及 t0191 门禁顺序修正语义失效，已按 AGENTS.md 整体删除并以以下用例覆盖新语义。
    @Test
    fun `notifications disabled never blocks write secure rebind or accessibility guidance`() {
        val rebindDecision = AccessibilitySelfHeal.decide(
            snapshot(bound = false, notifications = false, writeSecure = true, registered = true),
            component,
        )
        assertEquals(SelfHealAction.REBIND, rebindDecision.action)

        val unregisteredRebind = AccessibilitySelfHeal.decide(
            snapshot(bound = false, notifications = false, writeSecure = true, registered = false),
            component,
        )
        assertEquals(SelfHealAction.REBIND, unregisteredRebind.action)

        val noPermRegistered = AccessibilitySelfHeal.decide(
            snapshot(bound = false, notifications = false, writeSecure = false, registered = true),
            component,
        )
        assertEquals(SelfHealAction.SHOW_GUIDANCE, noPermRegistered.action)
        assertTrue(noPermRegistered.reason.contains("关闭再开启一次"))

        val noPermUnregistered = AccessibilitySelfHeal.decide(
            snapshot(bound = false, notifications = false, writeSecure = false, registered = false),
            component,
        )
        assertEquals(SelfHealAction.SHOW_GUIDANCE, noPermUnregistered.action)
        assertTrue(noPermUnregistered.reason.contains("开启欧宝"))
    }

    @Test
    fun `accessibility settings intent carries fragment args key for obot service`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = com.obot.app.ui.ReadinessNavigator.buildAccessibilitySettingsIntents(app.packageName)
        val primary = intents.first()
        val expectedComponent = AccessibilitySelfHeal.componentName(app)
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, primary.action)
        assertEquals(expectedComponent, primary.getStringExtra(":settings:fragment_args_key"))
        val fragmentArgs = primary.getBundleExtra(":settings:show_fragment_args")
        assertEquals(expectedComponent, fragmentArgs?.getString(":settings:fragment_args_key"))
    }

    @Test
    fun `recovery ui reports system restriction message when rebind throws and falls back to settings`() {
        val controller = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java)
        val activity = controller.setup().get()
        try {
            val feedback = com.obot.app.ui.AccessibilityRecoveryUi.recover(
                activity = activity,
                snapshot = snapshot(bound = false, writeSecure = true, registered = true).copy(
                    enabledServices = AccessibilitySelfHeal.componentName(activity),
                ),
                decisionProvider = { _, _ -> SelfHealDecision(SelfHealAction.REBIND, "不应原样透传旧理由") },
                rebindRunner = { _, _ -> throw SecurityException("WRITE_SECURE_SETTINGS denied") },
            )
            assertTrue("重绑异常回落设置页必须提示受系统限制，实际=$feedback", feedback.contains("受系统限制"))
            assertEquals(
                Settings.ACTION_ACCESSIBILITY_SETTINGS,
                org.robolectric.Shadows.shadowOf(activity).nextStartedActivity?.action,
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `write secure settings triggers rebind whether registered or not`() {
        val registered = AccessibilitySelfHeal.decide(
            snapshot(bound = false, writeSecure = true, registered = true), component
        )
        val unregistered = AccessibilitySelfHeal.decide(
            snapshot(bound = false, writeSecure = true, registered = false), component
        )
        assertEquals(SelfHealAction.REBIND, registered.action)
        assertEquals(SelfHealAction.REBIND, unregistered.action)
    }

    @Test
    fun `missing write secure settings shows guidance without looping`() {
        val registered = AccessibilitySelfHeal.decide(
            snapshot(bound = false, writeSecure = false, registered = true), component
        )
        val unregistered = AccessibilitySelfHeal.decide(
            snapshot(bound = false, writeSecure = false, registered = false), component
        )
        assertEquals(SelfHealAction.SHOW_GUIDANCE, registered.action)
        assertEquals(SelfHealAction.SHOW_GUIDANCE, unregistered.action)
    }

    @Test
    fun `registered detection matches exact component entries`() {
        assertTrue(AccessibilitySelfHeal.isRegistered("com.other/.Svc:$component", component))
        assertTrue(AccessibilitySelfHeal.isRegistered(component.uppercase(), component))
        assertFalse(AccessibilitySelfHeal.isRegistered("com.other/.Svc", component))
        assertFalse(AccessibilitySelfHeal.isRegistered(null, component))
    }

    @Test
    fun `apply rebind preserves other services and avoids duplicates`() {
        val context = RuntimeEnvironment.getApplication()
        val realComponent = AccessibilitySelfHeal.componentName(context)
        val key = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        Settings.Secure.putString(context.contentResolver, key, "com.other/.Svc")
        AccessibilitySelfHeal.applyRebind(context, realComponent)
        AccessibilitySelfHeal.applyRebind(context, realComponent)
        val after = Settings.Secure.getString(context.contentResolver, key)
        assertTrue(after.contains("com.other/.Svc"))
        assertEquals(1, after.split(":").count { it.equals(realComponent, ignoreCase = true) })
    }

    @Test
    fun `retry policy stops looping then recovers after cooldown`() {
        assertTrue(SelfHealRetryPolicy.allow(0, 0L))
        assertTrue(SelfHealRetryPolicy.allow(SelfHealRetryPolicy.MAX_ATTEMPTS - 1, 0L))
        assertFalse(SelfHealRetryPolicy.allow(SelfHealRetryPolicy.MAX_ATTEMPTS, 0L))
        assertFalse(SelfHealRetryPolicy.allow(SelfHealRetryPolicy.MAX_ATTEMPTS, SelfHealRetryPolicy.COOLDOWN_MS - 1))
        assertTrue(SelfHealRetryPolicy.allow(SelfHealRetryPolicy.MAX_ATTEMPTS, SelfHealRetryPolicy.COOLDOWN_MS))
    }

    private fun snapshot(
        bound: Boolean = false,
        notifications: Boolean = true,
        writeSecure: Boolean = false,
        registered: Boolean = false
    ) = AccessibilitySnapshot(
        serviceBound = bound,
        enabledServices = if (registered) component else null,
        hasWriteSecureSettings = writeSecure,
        notificationsEnabled = notifications
    )
}
