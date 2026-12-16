package com.obot.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SystemIntentTest {
    @Test
    fun `fast path resolves deterministic system intents without coordinates`() {
        assertEquals(SystemIntent.Launch(AgentPackages.TEST_APP, AgentPackages.TEST_HOME), IntentFastPath.resolve("打开测试App"))
        assertEquals(SystemIntent.Launch(AgentPackages.SETTINGS), IntentFastPath.resolve("打开设置"))
        assertEquals(SystemIntent.Home, IntentFastPath.resolve("回到桌面"))
        assertEquals(SystemIntent.Back, IntentFastPath.resolve("返回"))
        assertEquals(SystemIntent.DeepLink("obot://wake"), IntentFastPath.resolve("obot://wake"))
    }

    @Test
    fun `compound instructions are left to the vision loop`() {
        assertNull(IntentFastPath.resolve("设置一个倒计时"))
        assertNull(IntentFastPath.resolve("返回并删除那条记录"))
        assertNull(IntentFastPath.resolve("打开设置后输入密码"))
    }

    @Test
    fun `unrecognised goal has no fast path`() {
        assertNull(IntentFastPath.resolve("在表单里输入你好并提交"))
        assertNull(IntentFastPath.resolve("  "))
    }

    @Test
    fun `risk guard pauses on protected conditions`() {
        val safe = UiSnapshot(AgentPackages.TEST_APP)
        assertEquals(RiskVerdict.ALLOW, RiskGuard.evaluate(safe))
        assertEquals(RiskVerdict.PAUSE, RiskGuard.evaluate(safe.copy(locked = true)))
        assertEquals(RiskVerdict.PAUSE, RiskGuard.evaluate(safe.copy(secureFrame = true)))
        assertEquals(RiskVerdict.PAUSE, RiskGuard.evaluate(safe.copy(passwordField = true)))
        assertEquals(RiskVerdict.PAUSE, RiskGuard.evaluate(safe.copy(foregroundPackage = "com.tencent.mm", allowedPackage = false)))
        assertEquals(RiskVerdict.PAUSE, RiskGuard.evaluate(safe.copy(suspiciousText = "确认支付")))
    }
}
