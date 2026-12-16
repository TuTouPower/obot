package com.obot.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AtomicGuardPolicyTest {
    private val unlockedApp = UiSnapshot(foregroundPackage = "com.tencent.mm", allowedPackage = true)
    private val lockedApp = unlockedApp.copy(locked = true)

    @Test
    fun `null snapshot fails closed for effectful actions`() {
        listOf<AgentAction>(
            AgentAction.Tap(10, 20),
            AgentAction.TapElement("提交"),
            AgentAction.LongPress(10, 20),
            AgentAction.Swipe(1, 2, 3, 4, 300),
            AgentAction.Pinch(500, 500, directionIn = true, magnitude = "short"),
            AgentAction.DoubleTap(500, 500),
            AgentAction.Drag(1, 2, 3, 4),
            AgentAction.Type("hello"),
            AgentAction.Key("enter"),
            AgentAction.Launch("com.obot.testapp"),
            AgentAction.Back,
        ).forEach { action ->
            assertEquals(
                "空快照下 ${action.javaClass.simpleName} 必须 fail-closed",
                AtomicGuardPolicy.SNAPSHOT_UNAVAILABLE,
                AtomicGuardPolicy.evaluate(action, riskGuardEnabled = false, snapshot = null),
            )
        }
    }

    @Test
    fun `null snapshot still allows wait home and read only actions`() {
        listOf<AgentAction>(
            AgentAction.Wait(500),
            AgentAction.Home,
            AgentAction.ReadScreen,
            AgentAction.RequestImage,
            AgentAction.ListApps(),
            AgentAction.Remember("k", "v"),
        ).forEach { action ->
            assertNull(
                "空快照下非效应动作 ${action.javaClass.simpleName} 应放行",
                AtomicGuardPolicy.evaluate(action, riskGuardEnabled = true, snapshot = null),
            )
        }
    }

    @Test
    fun `lock screen touch ban survives turning risk guard off`() {
        assertEquals(
            AtomicGuardPolicy.LOCKED,
            AtomicGuardPolicy.evaluate(AgentAction.Tap(10, 20), riskGuardEnabled = false, snapshot = lockedApp),
        )
        assertEquals(
            AtomicGuardPolicy.LOCKED,
            AtomicGuardPolicy.evaluate(AgentAction.Type("secret"), riskGuardEnabled = false, snapshot = lockedApp),
        )
        assertEquals(
            AtomicGuardPolicy.LOCKED,
            AtomicGuardPolicy.evaluate(AgentAction.Tap(10, 20), riskGuardEnabled = true, snapshot = lockedApp),
        )
    }

    @Test
    fun `risk guard off allows actions on unlocked ordinary apps`() {
        assertNull(AtomicGuardPolicy.evaluate(AgentAction.Tap(10, 20), false, unlockedApp))
        assertNull(
            AtomicGuardPolicy.evaluate(
                AgentAction.Tap(10, 20),
                false,
                unlockedApp.copy(passwordField = true, secureFrame = true, allowedPackage = false),
            ),
        )
        // AC-0003：关闭风险拦截后支付类动作同样放行。
        assertNull(
            AtomicGuardPolicy.evaluate(
                AgentAction.Tap(10, 20),
                false,
                unlockedApp.copy(suspiciousText = "确认支付"),
            ),
        )
        assertNull(AtomicGuardPolicy.evaluate(AgentAction.Wait(10), false, lockedApp))
    }

    @Test
    fun `risk guard on still blocks password secure frames and incoming calls`() {
        assertTrue(
            AtomicGuardPolicy.evaluate(AgentAction.Tap(10, 20), true, unlockedApp.copy(passwordField = true))!!
                .contains("密码"),
        )
        assertTrue(
            AtomicGuardPolicy.evaluate(AgentAction.Tap(10, 20), true, unlockedApp.copy(secureFrame = true))!!
                .contains("受保护"),
        )
        assertTrue(
            AtomicGuardPolicy.evaluate(AgentAction.Tap(10, 20), true, unlockedApp.copy(incomingCall = true))!!
                .contains("来电"),
        )
        assertNull(AtomicGuardPolicy.evaluate(AgentAction.Tap(10, 20), true, unlockedApp))
    }

    @Test
    fun `self app guard still allows non effectful wait and reads`() {
        assertTrue(ActionGuardrailState.isAllowedOnSelfApp(AgentAction.Wait(100)))
        assertTrue(ActionGuardrailState.isAllowedOnSelfApp(AgentAction.ReadScreen))
        assertFalse(ActionGuardrailState.isAllowedOnSelfApp(AgentAction.Tap(1, 2)))
    }

    @Test
    fun `effectful action classification excludes read only and terminal actions`() {
        assertTrue(RiskGuard.isEffectfulAction(AgentAction.Tap(1, 2)))
        assertTrue(RiskGuard.isEffectfulAction(AgentAction.TapElement("提交")))
        assertTrue(RiskGuard.isEffectfulAction(AgentAction.Type("a")))
        assertTrue(RiskGuard.isEffectfulAction(AgentAction.Launch("com.obot.testapp")))
        assertTrue(RiskGuard.isEffectfulAction(AgentAction.Back))
        assertFalse(RiskGuard.isEffectfulAction(AgentAction.Wait(10)))
        assertFalse(RiskGuard.isEffectfulAction(AgentAction.Home))
        assertFalse(RiskGuard.isEffectfulAction(AgentAction.ReadScreen))
        assertFalse(RiskGuard.isEffectfulAction(AgentAction.RequestImage))
        assertFalse(RiskGuard.isEffectfulAction(AgentAction.ListApps()))
        assertFalse(RiskGuard.isEffectfulAction(AgentAction.Remember("k", "v")))
        assertFalse(RiskGuard.isEffectfulAction(AgentAction.Finish))
    }

    /**
     * 动作全集对账：新增 sealed 子类必须在此显式归类，否则用例失败。
     * 生产实现为 fail-safe 白名单（未列出即按效应动作），本用例保证分类不会悄悄漂移。
     */
    @Test
    fun `every agent action subclass is explicitly classified`() {
        val effectful = setOf("Tap", "TapElement", "LongPress", "Swipe", "Pinch", "DoubleTap", "Drag", "Type", "Key", "Launch", "Back")
        val nonEffectful = setOf("Wait", "ListApps", "ReadScreen", "RequestImage", "Remember", "Home", "Finish")
        val declared = AgentAction::class.java.declaredClasses
            .filter { AgentAction::class.java.isAssignableFrom(it) }
            .map { it.simpleName }
            .toSet()
        assertEquals(
            "新增动作必须同时更新 effectful/nonEffectful 归类",
            effectful + nonEffectful,
            declared,
        )
    }

    @Test
    fun `unlocked risk screens allow safe escape actions while still blocking touch type and deep links`() {
        val emptyPkgSnap = UiSnapshot(foregroundPackage = "", allowedPackage = false)
        val unlistedSnap = UiSnapshot(foregroundPackage = "com.example.unlisted", allowedPackage = false)
        val secureSnap = unlockedApp.copy(secureFrame = true)
        val passwordSnap = unlockedApp.copy(passwordField = true)
        val callSnap = unlockedApp.copy(incomingCall = true)

        listOf(emptyPkgSnap, unlistedSnap, secureSnap, passwordSnap, callSnap).forEach { snap ->
            listOf<AgentAction>(
                AgentAction.Back,
                AgentAction.Home,
                AgentAction.Wait(100),
                AgentAction.Key("back"),
                AgentAction.Key("home"),
                AgentAction.Key("homescreen"),
                AgentAction.Key("recents"),
                AgentAction.Launch(AgentPackages.TEST_APP),
                AgentAction.Launch("设置"),
            ).forEach { escape ->
                assertNull(
                    "非锁屏风险态 ${snap.foregroundPackage}/${snap.secureFrame}/${snap.passwordField}/${snap.incomingCall} 下应放行逃逸 ${escape.javaClass.simpleName}",
                    AtomicGuardPolicy.evaluate(escape, riskGuardEnabled = true, snapshot = snap),
                )
            }

            listOf<AgentAction>(
                AgentAction.Tap(100, 200),
                AgentAction.LongPress(100, 200),
                AgentAction.Swipe(100, 200, 300, 400, 300),
                AgentAction.DoubleTap(100, 200),
                AgentAction.Drag(100, 200, 300, 400),
                AgentAction.Pinch(500, 500, directionIn = true, magnitude = "short"),
                AgentAction.Type("123456"),
                AgentAction.Key("enter"),
                AgentAction.Launch("obot://wake"),
                AgentAction.Launch("alipays://platformapi/startapp"),
                AgentAction.Launch("https://example.com"),
                AgentAction.Launch(AgentPackages.SELF_APP),
            ).forEach { blocked ->
                assertFalse(
                    "非锁屏风险态下仍应拦截 ${blocked.javaClass.simpleName}",
                    AtomicGuardPolicy.evaluate(blocked, riskGuardEnabled = true, snapshot = snap).isNullOrBlank(),
                )
            }
        }

        // 切向当前同包风险应用自身的 Launch 不构成“切离风险页”，不享受逃逸豁免。
        assertFalse(
            AtomicGuardPolicy.evaluate(AgentAction.Launch("com.tencent.mm"), true, secureSnap).isNullOrBlank(),
        )
    }

    @Test
    fun `lock screen hard blocks back launch and escape keys regardless of risk guard switch`() {
        listOf(true, false).forEach { guardOn ->
            listOf<AgentAction>(
                AgentAction.Back,
                AgentAction.Key("back"),
                AgentAction.Key("home"),
                AgentAction.Key("recents"),
                AgentAction.Launch(AgentPackages.TEST_APP),
                AgentAction.Tap(100, 200),
                AgentAction.Type("abc"),
            ).forEach { action ->
                assertEquals(
                    AtomicGuardPolicy.LOCKED,
                    AtomicGuardPolicy.evaluate(action, riskGuardEnabled = guardOn, snapshot = lockedApp),
                )
            }
        }
    }

    @Test
    fun `launch escape respects non-identity resolveLaunchPackage for self and same-package aliases`() {
        val resolver: (String) -> String? = { target ->
            when (target.trim()) {
                "设置" -> AgentPackages.SETTINGS
                "欧宝" -> AgentPackages.SELF_APP
                else -> target
            }
        }
        val settingsRisk = UiSnapshot(
            foregroundPackage = AgentPackages.SETTINGS,
            allowedPackage = true,
            secureFrame = true,
        )
        assertFalse(
            "解析后仍为当前风险前景包的中文别名 Launch 必须被拒绝",
            AtomicGuardPolicy.evaluate(AgentAction.Launch("设置"), riskGuardEnabled = true, snapshot = settingsRisk, resolveLaunchPackage = resolver).isNullOrBlank(),
        )
        assertFalse(
            "解析后为自身包名或大写自身包名均不能作为风险页逃逸放行",
            AtomicGuardPolicy.evaluate(AgentAction.Launch("欧宝"), riskGuardEnabled = true, snapshot = settingsRisk, resolveLaunchPackage = resolver).isNullOrBlank(),
        )
        assertNull(
            "切离当前非允许包往设置中文别名时允许逃逸",
            AtomicGuardPolicy.evaluate(
                AgentAction.Launch("设置"),
                riskGuardEnabled = true,
                snapshot = UiSnapshot(foregroundPackage = "com.example.unlisted", allowedPackage = false),
                resolveLaunchPackage = resolver,
            ),
        )
    }
}
