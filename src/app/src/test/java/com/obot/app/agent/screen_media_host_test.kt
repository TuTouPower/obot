package com.obot.app.agent

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import com.obot.app.api.ApiHttpRequest
import com.obot.app.api.OpenApiController
import com.obot.app.api.StandaloneOpenApiRuntime
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** t0151/t0230：亮屏决策与安全锁真值表、媒体流拷贝上限与保活开关持久化（宿主层）。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class ScreenMediaHostTest {

    @Before
    fun setUp() {
        StandaloneAgentHost.resetForTest()
    }

    @After
    fun tearDown() {
        StandaloneAgentHost.releaseKeepAwakeLock()
        StandaloneAgentHost.resetForTest()
    }

    @Test
    fun `wake decision matrix blocks only locked secure and allows swipe only for non secure locked`() {
        // 仅当前真正锁定且设安全锁时拒绝（不下发手势）；未锁（含已设安全锁）为 AWAKE。
        assertEquals(
            "LOCKED_SECURITY_REQUIRED",
            StandaloneAgentHost.wakeDecision(interactive = true, locked = true, secure = true, dismissSwipe = true),
        )
        assertEquals(
            "LOCKED_SECURITY_REQUIRED",
            StandaloneAgentHost.wakeDecision(interactive = false, locked = true, secure = true, dismissSwipe = false),
        )
        // 无安全锁滑动锁 + dismiss -> 尝试上滑
        assertEquals(
            "ATTEMPT_SWIPE",
            StandaloneAgentHost.wakeDecision(interactive = true, locked = true, secure = false, dismissSwipe = true),
        )
        // 无安全锁滑动锁但不要求划除 -> 亮屏即止
        assertEquals(
            "WOKE_LOCKED",
            StandaloneAgentHost.wakeDecision(interactive = true, locked = true, secure = false, dismissSwipe = false),
        )
        assertEquals(
            "WOKE_LOCKED",
            StandaloneAgentHost.wakeDecision(interactive = false, locked = true, secure = false, dismissSwipe = false),
        )
        // 熄屏锁定 + 无安全锁 + 要求上滑：唤醒后同样尝试上滑（组合补格）
        assertEquals(
            "ATTEMPT_SWIPE",
            StandaloneAgentHost.wakeDecision(interactive = false, locked = true, secure = false, dismissSwipe = true),
        )
        // 已亮屏未锁（未设安全锁）也不得再滑动
        assertEquals(
            "AWAKE",
            StandaloneAgentHost.wakeDecision(interactive = true, locked = false, secure = false, dismissSwipe = true),
        )
        // 已亮屏未锁且已设安全锁为 AWAKE（t0230）
        assertEquals(
            "AWAKE",
            StandaloneAgentHost.wakeDecision(interactive = true, locked = false, secure = true, dismissSwipe = true),
        )
    }

    @Test
    fun `wake decision covers all locked secure dismiss combinations independent of interactive`() {
        data class WakeCase(val locked: Boolean, val secure: Boolean, val dismiss: Boolean, val expected: String)
        // 8 组 locked/secure/dismiss 决策唯一组合；interactive 不影响决策（息屏亮屏集成由 wakeScreen 用例覆盖）。
        val cases = listOf(
            WakeCase(true, true, true, "LOCKED_SECURITY_REQUIRED"),
            WakeCase(true, true, false, "LOCKED_SECURITY_REQUIRED"),
            WakeCase(true, false, true, "ATTEMPT_SWIPE"),
            WakeCase(true, false, false, "WOKE_LOCKED"),
            WakeCase(false, true, true, "AWAKE"),
            WakeCase(false, true, false, "AWAKE"),
            WakeCase(false, false, true, "AWAKE"),
            WakeCase(false, false, false, "AWAKE"),
        )
        for (interactive in listOf(true, false)) {
            for (case in cases) {
                assertEquals(
                    "interactive=$interactive locked=${case.locked} secure=${case.secure} dismiss=${case.dismiss}",
                    case.expected,
                    StandaloneAgentHost.wakeDecision(interactive, case.locked, case.secure, case.dismiss),
                )
            }
        }
    }

    @Test
    fun `wakeScreen pointer missing after waking reports interactive true`() {
        val app = RuntimeEnvironment.getApplication()
        val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val keyguard = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        shadowOf(power).setIsInteractive(false)
        shadowOf(keyguard).setKeyguardLocked(true)
        shadowOf(keyguard).setIsKeyguardSecure(false)
        // 无安全锁锁定且要求滑除，但指针缺失：已持唤醒锁点亮屏幕，失败回执 interactive 不得回旧 false。
        val result = StandaloneAgentHost.wakeScreen(app, dismissSwipe = true)
        assertEquals("WAKE_FAILED", result.state)
        assertTrue("临时锁已点亮后失败回执 interactive 应为 true", result.interactive)
        assertTrue(result.keyguardLocked)
        assertFalse(result.keyguardSecure)
    }

    @Test
    fun `wakeScreen returns AWAKE without gesture when secure device is already unlocked`() {
        val app = RuntimeEnvironment.getApplication()
        val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val keyguard = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        shadowOf(power).setIsInteractive(true)
        shadowOf(keyguard).setKeyguardLocked(false)
        shadowOf(keyguard).setIsKeyguardSecure(true)
        // 未安装外设指针：若误走滑动分支会因 activePointer()==null 返回 WAKE_FAILED。
        listOf(false, true).forEach { dismiss ->
            val result = StandaloneAgentHost.wakeScreen(app, dismiss)
            assertEquals("dismiss=$dismiss", "AWAKE", result.state)
            assertTrue(result.interactive)
            assertFalse(result.keyguardLocked)
            assertTrue(result.keyguardSecure)
        }
    }

    @Test
    fun `wakeScreen wakes off screen unlocked secure device and reports AWAKE`() {
        val app = RuntimeEnvironment.getApplication()
        val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val keyguard = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        shadowOf(power).setIsInteractive(false)
        shadowOf(keyguard).setKeyguardLocked(false)
        shadowOf(keyguard).setIsKeyguardSecure(true)
        listOf(false, true).forEach { dismiss ->
            val result = StandaloneAgentHost.wakeScreen(app, dismiss)
            assertEquals("dismiss=$dismiss", "AWAKE", result.state)
            assertTrue("成功持 ACQUIRE_CAUSES_WAKEUP 临时锁后应报告已亮屏", result.interactive)
            assertFalse(result.keyguardLocked)
            assertTrue(result.keyguardSecure)
        }
    }

    @Test
    fun `wakeScreen rejects really locked secure device without gesture`() {
        val app = RuntimeEnvironment.getApplication()
        val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val keyguard = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        shadowOf(power).setIsInteractive(true)
        shadowOf(keyguard).setKeyguardLocked(true)
        shadowOf(keyguard).setIsKeyguardSecure(true)
        listOf(false, true).forEach { dismiss ->
            val result = StandaloneAgentHost.wakeScreen(app, dismiss)
            assertEquals("LOCKED_SECURITY_REQUIRED", result.state)
            assertTrue(result.interactive)
            assertTrue(result.keyguardLocked)
            assertTrue(result.keyguardSecure)
        }
    }

    @Test
    fun `screen wake api maps secure unlocked to 200 AWAKE and locked secure to 409`() {
        val app = RuntimeEnvironment.getApplication()
        val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val keyguard = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val store = LocalAgentStore(app, InMemorySecretStore())
        val api = OpenApiController(StandaloneOpenApiRuntime(app, store))
        fun wake(dismiss: Boolean) = api.handle(
            ApiHttpRequest(
                method = "POST",
                path = "/v1/screen/wake",
                query = emptyMap(),
                headers = emptyMap(),
                body = JSONObject().put("dismiss_swipe", dismiss).toString().toByteArray(),
                remoteAddress = "127.0.0.1",
            ),
        )

        shadowOf(power).setIsInteractive(true)
        shadowOf(keyguard).setKeyguardLocked(false)
        shadowOf(keyguard).setIsKeyguardSecure(true)
        listOf(false, true).forEach { dismiss ->
            val response = wake(dismiss)
            assertEquals(200, response.status)
            val body = requireNotNull(response.json)
            assertEquals("AWAKE", body.getString("state"))
            assertEquals(true, body.getBoolean("interactive"))
            assertEquals(false, body.getBoolean("keyguard_locked"))
            assertEquals(true, body.getBoolean("keyguard_secure"))
        }

        shadowOf(keyguard).setKeyguardLocked(true)
        val locked = wake(true)
        assertEquals(409, locked.status)
        val lockedBody = requireNotNull(locked.json)
        assertEquals("LOCKED_SECURITY_REQUIRED", lockedBody.getString("error_code"))
        assertFalse(lockedBody.getBoolean("ok"))
    }

    @Test
    fun `copyMediaBounded copies within limit and rejects overflow`() {
        val out = ByteArrayOutputStream()
        val written = StandaloneAgentHost.copyMediaBounded(
            ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 5)), out, maxBytes = 5,
        )
        assertEquals(5L, written)
        assertEquals(5, out.size())

        try {
            StandaloneAgentHost.copyMediaBounded(
                ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 5, 6)), ByteArrayOutputStream(), maxBytes = 5,
            )
            fail("超限应抛 TOO_LARGE")
        } catch (expected: IllegalStateException) {
            assertEquals("TOO_LARGE", expected.message)
        }
    }

    @Test
    fun `keep awake setting persists across store reload`() {
        // 持久化面经 LocalAgentStore 内存秘密替身验证（AndroidKeyStore 在 Robolectric 不可用）；
        // 宿主 setKeepAwake 的落盘路径即此 updateConfig，唤醒锁持有由真机 dumpsys 实证。
        val context = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        assertTrue(
            LocalAgentStore(context, secrets).updateConfig { it.copy(keepAwakeEnabled = true) } != null,
        )
        assertTrue(LocalAgentStore(context, secrets).loadConfig().keepAwakeEnabled)
        assertTrue(
            LocalAgentStore(context, secrets).updateConfig { it.copy(keepAwakeEnabled = false) } != null,
        )
        assertFalse(LocalAgentStore(context, secrets).loadConfig().keepAwakeEnabled)
    }
}
