package com.obot.app.agent

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 护栏 fail-closed 在生产原子动作入口上的接线验证（不只是纯策略单测）。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class AtomicGuardWiringTest {
    @Before
    fun setUp() {
        StandaloneAgentHost.resetForTest()
    }

    @After
    fun tearDown() {
        StandaloneAgentHost.resetForTest()
    }

    @Test
    fun `atomic tap without an accessibility snapshot is rejected as risk blocked`() {
        val result = StandaloneAgentHost.executeAtomicAction(AgentAction.Tap(10, 20), riskGuardEnabled = false)
        assertFalse(result.ok)
        assertEquals(ActionErrorCode.RISK_BLOCKED, result.error?.code)
        assertTrue(result.reason.contains(AtomicGuardPolicy.SNAPSHOT_UNAVAILABLE))
    }

    @Test
    fun `atomic type without an accessibility snapshot is rejected even with risk guard off`() {
        val result = StandaloneAgentHost.executeAtomicAction(AgentAction.Type("hello"), riskGuardEnabled = false)
        assertFalse(result.ok)
        assertEquals(ActionErrorCode.RISK_BLOCKED, result.error?.code)
    }

    @Test
    fun `atomic wait without a snapshot is not blocked by the guard`() {
        val result = StandaloneAgentHost.executeAtomicAction(AgentAction.Wait(10), riskGuardEnabled = false)
        assertNotEquals(ActionErrorCode.RISK_BLOCKED, result.error?.code)
    }

    @Test
    fun `minimal atomic action shows running capsule and stops mid execution`() {
        fun awaitPhase(phase: CapsulePhase): Boolean {
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline) {
                if (StandaloneAgentHost.sessionState.value.phase == phase) return true
                Thread.sleep(10)
            }
            return false
        }

        val result = java.util.concurrent.atomic.AtomicReference<ExecutionResult?>()
        val worker = Thread {
            result.set(StandaloneAgentHost.executeAtomicAction(AgentAction.Wait(5000), riskGuardEnabled = false))
        }
        worker.start()
        assertTrue("极简原子动作执行期间必须进入悬浮运行态", awaitPhase(CapsulePhase.RUNNING))

        // 执行中走生产停止路径：等待立即中断，胶囊保留已停止态。
        StandaloneAgentHost.hardStop()
        worker.join(3000)
        assertFalse("点击停止后等待不得继续跑满时长", worker.isAlive)
        assertFalse(result.get()?.ok ?: true)
        assertTrue(result.get()?.reason?.contains("已停止") == true)
        assertEquals(CapsulePhase.STOPPED, StandaloneAgentHost.sessionState.value.phase)

        // 停止残留时新原子动作重新发布运行态，正常结束后恢复先前已停止态。
        val second = java.util.concurrent.atomic.AtomicReference<ExecutionResult?>()
        val secondWorker = Thread {
            second.set(StandaloneAgentHost.executeAtomicAction(AgentAction.Wait(600), riskGuardEnabled = false))
        }
        secondWorker.start()
        assertTrue("停止后的新原子动作必须重新发布运行态", awaitPhase(CapsulePhase.RUNNING))
        secondWorker.join(3000)
        assertFalse(secondWorker.isAlive)
        assertEquals(CapsulePhase.STOPPED, StandaloneAgentHost.sessionState.value.phase)
    }

    @Test
    fun `minimal mode stop releases real host atomic slot and delayed old wait stays stopped while replacement runs`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val store = LocalAgentStore(app, InMemorySecretStore())
        store.saveConfig(testAgentConfig(minimalMode = true))
        val runtime = com.obot.app.api.StandaloneOpenApiRuntime(app, store)
        val api = com.obot.app.api.OpenApiController(runtime)
        fun request(method: String, path: String, body: String = "") = com.obot.app.api.ApiHttpRequest(
            method = method,
            path = path,
            query = emptyMap(),
            headers = emptyMap(),
            body = body.toByteArray(),
            remoteAddress = "127.0.0.1",
        )
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val oldFuture = pool.submit<com.obot.app.api.ApiHttpResponse> {
                api.handle(request("POST", "/v1/actions/wait", """{"ms":5000}"""))
            }
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
            while (!runtime.isExecutionBusy() && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue("旧原子等待应占用真实宿主执行槽", runtime.isExecutionBusy())

            val stopped = api.handle(request("POST", "/v1/tasks/stop"))
            assertEquals(200, stopped.status)
            assertFalse("急停必须立即释放真实宿主原子执行槽", runtime.isExecutionBusy())

            val newFuture = pool.submit<com.obot.app.api.ApiHttpResponse> {
                api.handle(request("POST", "/v1/actions/wait", """{"ms":1200}"""))
            }
            val startDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
            while (!runtime.isExecutionBusy() && System.nanoTime() < startDeadline) Thread.sleep(5)
            assertTrue("急停后立即提交的新原子动作必须占槽执行", runtime.isExecutionBusy())

            // 旧等待在新动作 reset 全局停态后仍须保持已停止并快速退出，不得继续跑满 5 秒。
            val oldResponse = oldFuture.get(1, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(
                "旧等待应明确返回中止失败: status=${oldResponse.status} body=${oldResponse.json}",
                400,
                oldResponse.status,
            )
            assertEquals("EXECUTION_ABORTED", oldResponse.json?.getString("error_code"))
            assertFalse("旧等待退出时新动作仍在执行", newFuture.isDone)

            val third = api.handle(request("POST", "/v1/actions/back"))
            assertEquals("旧动作延迟退出不得误释放新动作执行槽", 409, third.status)
            assertEquals("BUSY", third.json?.getString("error_code"))

            val newResponse = newFuture.get(3, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(200, newResponse.status)
            assertTrue(newResponse.json!!.getBoolean("ok"))
            assertEquals(200, api.handle(request("POST", "/v1/actions/wait", """{"ms":100}""")).status)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `hardStop waits for atomic claim reset and callback registration critical section`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val store = LocalAgentStore(app, InMemorySecretStore())
        store.saveConfig(testAgentConfig(minimalMode = true))
        val runtime = com.obot.app.api.StandaloneOpenApiRuntime(app, store)
        val api = com.obot.app.api.OpenApiController(runtime)
        fun request(method: String, path: String, body: String = "") = com.obot.app.api.ApiHttpRequest(
            method = method,
            path = path,
            query = emptyMap(),
            headers = emptyMap(),
            body = body.toByteArray(),
            remoteAddress = "127.0.0.1",
        )
        val entered = java.util.concurrent.CountDownLatch(1)
        val releaseWindow = java.util.concurrent.CountDownLatch(1)
        StandaloneAgentHost.atomicAcquireHookForTest = {
            entered.countDown()
            releaseWindow.await(2, java.util.concurrent.TimeUnit.SECONDS)
        }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val oldFuture = pool.submit<com.obot.app.api.ApiHttpResponse> {
                api.handle(request("POST", "/v1/actions/wait", """{"ms":5000}"""))
            }
            assertTrue("旧动作应进入领取+注册临界区", entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            val stopFuture = pool.submit<com.obot.app.api.ApiHttpResponse> {
                api.handle(request("POST", "/v1/tasks/stop"))
            }
            Thread.sleep(120)
            assertFalse(
                "急停不得在原子领取/注册临界区内部插入清槽",
                stopFuture.isDone,
            )
            releaseWindow.countDown()
            assertEquals(200, stopFuture.get(3, java.util.concurrent.TimeUnit.SECONDS).status)
            val old = oldFuture.get(1, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals("旧等待必须被急停中止返回类型化失败", 400, old.status)
            assertEquals("EXECUTION_ABORTED", old.json?.getString("error_code"))
            assertFalse("急停后真实宿主槽必须已释放", runtime.isExecutionBusy())
            assertEquals(200, api.handle(request("POST", "/v1/actions/wait", """{"ms":100}""")).status)
        } finally {
            releaseWindow.countDown()
            StandaloneAgentHost.atomicAcquireHookForTest = null
            pool.shutdownNow()
        }
    }

    @Test
    fun `atomic actions wire secure frame, self-app risk toggle, and escape exemptions end to end`() {
        val controller = org.robolectric.Robolectric.buildService(com.obot.app.service.ObotAccessibilityService::class.java).create()
        val service = controller.get()
        var currentPkg = AgentPackages.TEST_APP
        try {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            service.observedWindowsHook = {
                listOf(
                    com.obot.app.service.ObservedWindow(
                        type = android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION,
                        isActive = true,
                        packageName = currentPkg,
                        nodes = listOf(
                            com.obot.app.service.ObservedNode(
                                label = "内容",
                                bounds = android.graphics.Rect(100, 200, 400, 320),
                                clickable = true,
                                editable = false,
                                password = false,
                            ),
                        ),
                    ),
                )
            }
            service.onDemandShotHook = { cb -> cb(com.obot.app.service.CaptureShotResult.SecureBlocked()) }
            assertTrue(service.captureOnDemandShot(timeoutMs = 500L) is com.obot.app.service.CaptureShotResult.SecureBlocked)

            // 1) FLAG_SECURE 触发后，全部效应触控/输入均必须被 RISK_BLOCKED 拦截，不得绕过返回 200 或仅因无外设返回 DISCONNECTED。
            listOf<AgentAction>(
                AgentAction.Tap(100, 200),
                AgentAction.LongPress(100, 200),
                AgentAction.Swipe(100, 200, 300, 400, 300),
                AgentAction.DoubleTap(100, 200),
                AgentAction.Drag(100, 200, 300, 400),
                AgentAction.Pinch(500, 500, directionIn = true, magnitude = "short"),
                AgentAction.Type("secret"),
            ).forEach { blocked ->
                val res = StandaloneAgentHost.executeAtomicAction(blocked, riskGuardEnabled = true)
                assertFalse("${blocked.javaClass.simpleName} 必须被受保护页拦截", res.ok)
                assertEquals(ActionErrorCode.RISK_BLOCKED, res.error?.code)
            }
            // 安全逃逸不被 RISK_BLOCKED 拦死。
            assertNotEquals(
                ActionErrorCode.RISK_BLOCKED,
                StandaloneAgentHost.executeAtomicAction(AgentAction.Back, riskGuardEnabled = true).error?.code,
            )

            // 2) 自身界面：风险开拦截点击但放行 Back/Key/外应用 Launch；风险关（非锁屏）放开软件层自拦。
            currentPkg = AgentPackages.SELF_APP
            val selfTap = StandaloneAgentHost.executeAtomicAction(AgentAction.Tap(100, 200), riskGuardEnabled = true)
            assertEquals(ActionErrorCode.RISK_BLOCKED, selfTap.error?.code)
            assertNotEquals(
                ActionErrorCode.RISK_BLOCKED,
                StandaloneAgentHost.executeAtomicAction(AgentAction.Back, riskGuardEnabled = true).error?.code,
            )
            assertNotEquals(
                ActionErrorCode.RISK_BLOCKED,
                StandaloneAgentHost.executeAtomicAction(AgentAction.Key("home"), riskGuardEnabled = true).error?.code,
            )
            assertNotEquals(
                ActionErrorCode.RISK_BLOCKED,
                StandaloneAgentHost.executeAtomicAction(AgentAction.Tap(100, 200), riskGuardEnabled = false).error?.code,
            )

            // 3) DEV_TEST 非白名单界面关风险时，触控仍被围栏拦但安全逃逸不被围栏死锁。
            currentPkg = "com.tencent.mm"
            StandaloneAgentHost.scopeModeProvider = { AgentScopeMode.DEV_TEST }
            val fenceTap = StandaloneAgentHost.executeAtomicAction(AgentAction.Tap(100, 200), riskGuardEnabled = false)
            assertEquals(ActionErrorCode.RISK_BLOCKED, fenceTap.error?.code)
            assertNotEquals(
                ActionErrorCode.RISK_BLOCKED,
                StandaloneAgentHost.executeAtomicAction(AgentAction.Back, riskGuardEnabled = false).error?.code,
            )
        } finally {
            service.onDemandShotHook = null
            service.observedWindowsHook = null
            StandaloneAgentHost.scopeModeProvider = null
            service.stopSharing()
            controller.destroy()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `atomic wiring enforces exact pass codes empty pkg launch fence and keyguard lock`() {
        val controller = org.robolectric.Robolectric.buildService(com.obot.app.service.ObotAccessibilityService::class.java).create()
        val service = controller.get()
        var currentPkg = ""
        val launched = mutableListOf<String>()
        try {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            service.observedWindowsHook = {
                listOf(
                    com.obot.app.service.ObservedWindow(
                        type = android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION,
                        isActive = true,
                        packageName = currentPkg,
                        nodes = emptyList(),
                    ),
                )
            }
            StandaloneAgentHost.scopeModeProvider = { AgentScopeMode.DAILY }

            // 1) 空包名场景：Tap 与深链 Launch 返回 RISK_BLOCKED；Back 实际到达执行器返回 PERIPHERAL_DISCONNECTED。
            assertEquals(
                ActionErrorCode.RISK_BLOCKED,
                StandaloneAgentHost.executeAtomicAction(AgentAction.Tap(100, 200), riskGuardEnabled = true).error?.code,
            )
            assertEquals(
                ActionErrorCode.RISK_BLOCKED,
                StandaloneAgentHost.executeAtomicAction(AgentAction.Launch("obot://wake"), riskGuardEnabled = true).error?.code,
            )
            assertEquals(
                ActionErrorCode.PERIPHERAL_DISCONNECTED,
                StandaloneAgentHost.executeAtomicAction(AgentAction.Back, riskGuardEnabled = true).error?.code,
            )

            // 2) 自身界面：纯外应用 Launch 成功触达 launch 回调，深链 Launch/大小写自启被拦截，关风控时 Tap 到达外设断连分支。
            currentPkg = AgentPackages.SELF_APP
            val externalLaunch = StandaloneAgentHost.executeAtomicAction(
                action = AgentAction.Launch("com.example.external"),
                riskGuardEnabled = true,
                launch = { target, _ ->
                    launched.add(target)
                    LaunchOutcome.Launched(target)
                },
            )
            assertTrue("externalLaunch failed: $externalLaunch", externalLaunch.ok)
            assertEquals(listOf("com.example.external"), launched)
            assertEquals(
                ActionErrorCode.RISK_BLOCKED,
                StandaloneAgentHost.executeAtomicAction(AgentAction.Launch("COM.OBOT.APP"), riskGuardEnabled = true).error?.code,
            )
            assertEquals(
                ActionErrorCode.RISK_BLOCKED,
                StandaloneAgentHost.executeAtomicAction(AgentAction.Launch("obot://wake"), riskGuardEnabled = true).error?.code,
            )
            assertEquals(
                ActionErrorCode.PERIPHERAL_DISCONNECTED,
                StandaloneAgentHost.executeAtomicAction(AgentAction.Key("home"), riskGuardEnabled = true).error?.code,
            )
            assertEquals(
                ActionErrorCode.PERIPHERAL_DISCONNECTED,
                StandaloneAgentHost.executeAtomicAction(AgentAction.Tap(100, 200), riskGuardEnabled = false).error?.code,
            )

            // 3) KeyguardManager 锁屏态：即便 riskGuardEnabled=false 且是逃逸动作也硬拒绝 RISK_BLOCKED。
            val km = service.getSystemService(android.content.Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
            org.robolectric.Shadows.shadowOf(km).setKeyguardLocked(true)
            assertEquals(
                ActionErrorCode.RISK_BLOCKED,
                StandaloneAgentHost.executeAtomicAction(AgentAction.Back, riskGuardEnabled = false).error?.code,
            )
            assertEquals(
                ActionErrorCode.RISK_BLOCKED,
                StandaloneAgentHost.executeAtomicAction(AgentAction.Key("home"), riskGuardEnabled = false).error?.code,
            )
            assertEquals(
                ActionErrorCode.RISK_BLOCKED,
                StandaloneAgentHost.executeAtomicAction(AgentAction.Launch(AgentPackages.TEST_APP), riskGuardEnabled = false).error?.code,
            )
        } finally {
            service.onDemandShotHook = null
            service.observedWindowsHook = null
            StandaloneAgentHost.scopeModeProvider = null
            service.stopSharing()
            controller.destroy()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        }
    }
}
