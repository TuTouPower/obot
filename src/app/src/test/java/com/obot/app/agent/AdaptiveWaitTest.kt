package com.obot.app.agent

import android.graphics.Rect
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.obot.app.service.AccessibilityUiObserver
import com.obot.app.service.ObotAccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], qualifiers = "w1080dp-h2400dp-mdpi")
class AdaptiveWaitTest {

    @Suppress("DEPRECATION")
    private fun installWindows(
        service: ObotAccessibilityService,
        appPackage: String,
        appItems: List<Triple<String, Rect, Boolean>>,
        systemText: String = "12:00",
        passwordText: String? = null,
    ) {
        val sysRoot = AccessibilityNodeInfo.obtain().apply {
            packageName = "com.android.systemui"
            text = systemText
            setBoundsInScreen(Rect(0, 0, 1080, 90))
        }
        val sysWin = AccessibilityWindowInfo.obtain()
        shadowOf(sysWin).apply {
            setType(AccessibilityWindowInfo.TYPE_SYSTEM)
            setActive(false)
            setBoundsInScreen(Rect(0, 0, 1080, 90))
            setRoot(sysRoot)
        }

        val appRoot = AccessibilityNodeInfo.obtain().apply {
            packageName = appPackage
            setBoundsInScreen(Rect(0, 90, 1080, 2400))
        }
        for ((label, bounds, clickable) in appItems) {
            val child = AccessibilityNodeInfo.obtain().apply {
                packageName = appPackage
                text = label
                isClickable = clickable
                setBoundsInScreen(bounds)
            }
            shadowOf(appRoot).addChild(child)
        }
        if (passwordText != null) {
            val pwd = AccessibilityNodeInfo.obtain().apply {
                packageName = appPackage
                text = passwordText
                isEditable = true
                isPassword = true
                setBoundsInScreen(Rect(100, 900, 900, 1020))
            }
            shadowOf(appRoot).addChild(pwd)
        }
        val appWin = AccessibilityWindowInfo.obtain()
        shadowOf(appWin).apply {
            setType(AccessibilityWindowInfo.TYPE_APPLICATION)
            setActive(true)
            setBoundsInScreen(Rect(0, 90, 1080, 2400))
            setRoot(appRoot)
        }
        shadowOf(service).setWindows(listOf(sysWin, appWin))
    }

    @Test
    fun `adaptive wait polls real AccessibilityUiObserver contentSignature for window change, static budget, null safety, and hard stop`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            shadowOf(Looper.getMainLooper()).idle()

            // 空服务回退 null 且密码节点内容严格脱敏为 ***
            val nullObserver = AccessibilityUiObserver(serviceProvider = { null })
            assertNull(nullObserver.contentSignature())

            installWindows(
                service,
                appPackage = "com.sankuai.meituan",
                appItems = listOf(Triple("加载中", Rect(300, 1000, 780, 1100), false)),
                passwordText = "secret-pin",
            )
            val observer = AccessibilityUiObserver(
                serviceProvider = { service },
                packageAllowed = { AgentPackages.isPackageAllowed(it, AgentScopeMode.DAILY) },
            )
            val initialSig = observer.contentSignature()
            assertNotNull(initialSig)
            assertTrue(initialSig!!.contains("加载中"))
            assertTrue(initialSig.contains("密码框:***"))
            assertFalse("contentSignature 不得明文包含密码节点内容", initialSig.contains("secret-pin"))

            // 1) 0..200ms 仅系统状态栏变化而应用内容静止，300ms 活动窗口新增「立即提交」节点后立即提前唤醒
            val clock = AtomicLong(0L)
            val stop = HardStopController { clock.get() }
            installWindows(
                service,
                appPackage = "com.sankuai.meituan",
                appItems = listOf(Triple("加载中", Rect(300, 1000, 780, 1100), false)),
                systemText = "12:00",
            )
            val actuator = PeripheralActuator(
                clientProvider = { null },
                pointerProvider = { null },
                textRouterProvider = { null },
                launcher = { LaunchOutcome.Failed("无法打开") },
                stop = stop,
                sleeper = { slice ->
                    clock.addAndGet(slice)
                    val items = if (clock.get() >= 300L) {
                        listOf(
                            Triple("订单确认页", Rect(100, 200, 600, 300), false),
                            Triple("立即提交", Rect(700, 2100, 1000, 2260), true),
                        )
                    } else {
                        listOf(Triple("加载中", Rect(300, 1000, 780, 1100), false))
                    }
                    // 故意每片变更 systemText，同时刷新活动窗口节点模拟系统多轮轮询，验证仅应用活动内容变更才唤醒
                    installWindows(
                        service,
                        appPackage = "com.sankuai.meituan",
                        appItems = items,
                        systemText = "12:${clock.get()}",
                    )
                },
                clockMs = { clock.get() },
                uiSignatureProvider = { observer.contentSignature() },
            )
            val earlyResult = actuator.execute(AgentAction.Wait(2_000))
            assertTrue(earlyResult.ok)
            assertEquals("活动窗口内容变化后应在 300ms 提前结束等待", 300L, clock.get())

            // 2) 活动窗口在多轮轮询回收节点期间保持静止（仅 systemText 变化），按 500ms 上限正常跑满结束
            clock.set(0L)
            val staticItems = listOf(Triple("静态详情页", Rect(100, 200, 600, 300), false))
            installWindows(service, appPackage = "com.sankuai.meituan", appItems = staticItems, systemText = "12:00")
            val staticActuator = PeripheralActuator(
                clientProvider = { null },
                pointerProvider = { null },
                textRouterProvider = { null },
                launcher = { LaunchOutcome.Failed("无法打开") },
                stop = HardStopController { clock.get() },
                sleeper = { slice ->
                    clock.addAndGet(slice)
                    installWindows(service, appPackage = "com.sankuai.meituan", appItems = staticItems, systemText = "12:${clock.get()}")
                },
                clockMs = { clock.get() },
                uiSignatureProvider = { observer.contentSignature() },
            )
            val staticResult = staticActuator.execute(AgentAction.Wait(500))
            assertTrue(staticResult.ok)
            assertEquals(500L, clock.get())

            // 3) 等待中途无障碍服务短暂返回 null 时不误报变化，按设定上限正常走完
            clock.set(0L)
            val transientNullResult = PeripheralActuator(
                clientProvider = { null },
                pointerProvider = { null },
                textRouterProvider = { null },
                launcher = { LaunchOutcome.Failed("无法打开") },
                stop = HardStopController { clock.get() },
                sleeper = { slice -> clock.addAndGet(slice) },
                clockMs = { clock.get() },
                uiSignatureProvider = { null },
            ).execute(AgentAction.Wait(200))
            assertTrue(transientNullResult.ok)
            assertEquals(200L, clock.get())

            // 4) 等待中途触发急停，在首个时间片后立即退出并返回未完成急停态
            clock.set(0L)
            val stop2 = HardStopController { clock.get() }
            installWindows(service, appPackage = "com.sankuai.meituan", appItems = staticItems)
            val stopActuator = PeripheralActuator(
                clientProvider = { null },
                pointerProvider = { null },
                textRouterProvider = { null },
                launcher = { LaunchOutcome.Failed("无法打开") },
                stop = stop2,
                sleeper = { slice ->
                    clock.addAndGet(slice)
                    installWindows(service, appPackage = "com.sankuai.meituan", appItems = staticItems)
                    if (clock.get() >= 200L) stop2.trigger()
                },
                clockMs = { clock.get() },
                uiSignatureProvider = { observer.contentSignature() },
            )
            val stopResult = stopActuator.execute(AgentAction.Wait(2_000))
            assertFalse(stopResult.ok)
            assertEquals(200L, clock.get())
        } finally {
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
