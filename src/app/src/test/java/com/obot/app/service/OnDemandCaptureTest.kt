package com.obot.app.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.obot.app.agent.Actuator
import com.obot.app.agent.AgentAction
import com.obot.app.agent.AgentFeedback
import com.obot.app.agent.AgentFrame
import com.obot.app.agent.AgentPackages
import com.obot.app.agent.AgentRunConfig
import com.obot.app.agent.Decider
import com.obot.app.agent.Decision
import com.obot.app.agent.ExecutionResult
import com.obot.app.agent.HardStopController
import com.obot.app.agent.LocalAgentRuntime
import com.obot.app.agent.ObservationView
import com.obot.app.agent.UiObserver
import com.obot.app.agent.UiSnapshot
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class OnDemandCaptureTest {

    @Test
    fun `api screenshot never encodes an ordinary password window with guard enabled`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            shadowOf(Looper.getMainLooper()).idle()
            service.observedWindowsHook = {
                listOf(ObservedWindow(
                    type = AccessibilityWindowInfo.TYPE_APPLICATION,
                    isActive = true,
                    packageName = AgentPackages.TEST_APP,
                    nodes = listOf(ObservedNode(
                        label = "密码",
                        bounds = Rect(100, 200, 400, 320),
                        clickable = true,
                        editable = true,
                        password = true,
                    )),
                ))
            }
            var captures = 0
            service.onDemandShotHook = { cb ->
                captures++
                cb(CaptureShotResult.Success("ZmFrZQ==", "hash", 1L, 1080, 2400))
            }
            val app = org.robolectric.RuntimeEnvironment.getApplication()
            val store = com.obot.app.agent.LocalAgentStore(app, com.obot.app.agent.InMemorySecretStore())
            val api = com.obot.app.api.OpenApiController(com.obot.app.api.StandaloneOpenApiRuntime(app, store))
            val response = api.handle(com.obot.app.api.ApiHttpRequest(
                "GET", "/v1/screenshot", emptyMap(), emptyMap(), byteArrayOf(), "127.0.0.1",
            ))
            assertEquals(403, response.status)
            assertNull(response.bytes)
            assertEquals(0, captures)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `production API checks resolved deep link package and waits for its foreground`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            shadowOf(Looper.getMainLooper()).idle()
            val app = org.robolectric.RuntimeEnvironment.getApplication()
            val store = com.obot.app.agent.LocalAgentStore(app, com.obot.app.agent.InMemorySecretStore())
            store.saveConfig(com.obot.app.agent.AgentConfig(scopeMode = com.obot.app.agent.AgentScopeMode.DEV_TEST))
            com.obot.app.agent.StandaloneAgentHost.scopeModeProvider = { store.loadConfig().scopeMode }
            val runtime = com.obot.app.api.StandaloneOpenApiRuntime(app, store)
            val manager = shadowOf(app.packageManager)
            fun register(uri: String, target: String) {
                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(uri))
                val info = android.content.pm.ResolveInfo().apply {
                    activityInfo = android.content.pm.ActivityInfo().apply {
                        packageName = target
                        name = "$target.TestReceiver"
                    }
                    isDefault = true
                }
                manager.addResolveInfoForIntent(intent, info)
            }
            val shadowApp = shadowOf(app)
            while (shadowApp.nextStartedActivity != null) Unit
            var postLaunchReads = 0
            service.observedWindowsHook = {
                val started = shadowApp.peekNextStartedActivity()
                val front = if (started != null && ++postLaunchReads >= 2) AgentPackages.TEST_APP else AgentPackages.SETTINGS
                listOf(ObservedWindow(
                    type = AccessibilityWindowInfo.TYPE_APPLICATION,
                    isActive = true,
                    packageName = front,
                    nodes = emptyList(),
                ))
            }
            register("obot://outside", "com.example.outside")
            val rejected = runtime.openUrl("obot://outside")
            assertFalse(rejected.allowed)
            assertNull(shadowApp.peekNextStartedActivity())

            register("obot://inside", AgentPackages.TEST_APP)
            val accepted = runtime.openUrl("obot://inside")
            assertTrue(accepted.reason, accepted.ok)
            assertEquals(AgentPackages.TEST_APP, accepted.foregroundPackage)
            assertEquals(AgentPackages.TEST_APP, shadowApp.peekNextStartedActivity().component?.packageName)
            assertTrue(postLaunchReads >= 2)
        } finally {
            com.obot.app.agent.StandaloneAgentHost.scopeModeProvider = null
            service.observedWindowsHook = null
            service.stopSharing()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `production API enforces unified deep link protocol and launch fence rules`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            shadowOf(Looper.getMainLooper()).idle()
            val app = org.robolectric.RuntimeEnvironment.getApplication()
            val store = com.obot.app.agent.LocalAgentStore(app, com.obot.app.agent.InMemorySecretStore())
            store.saveConfig(com.obot.app.agent.AgentConfig(scopeMode = com.obot.app.agent.AgentScopeMode.DEV_TEST))
            com.obot.app.agent.StandaloneAgentHost.scopeModeProvider = { store.loadConfig().scopeMode }
            val runtime = com.obot.app.api.StandaloneOpenApiRuntime(app, store)
            val manager = shadowOf(app.packageManager)
            fun register(uri: String, pkg: String, name: String = "$pkg.Receiver") {
                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(uri))
                val info = android.content.pm.ResolveInfo().apply {
                    activityInfo = android.content.pm.ActivityInfo().apply {
                        packageName = pkg
                        this.name = name
                    }
                    isDefault = true
                }
                manager.addResolveInfoForIntent(intent, info)
            }
            val shadowApp = shadowOf(app)
            while (shadowApp.nextStartedActivity != null) Unit
            var currentFront = AgentPackages.TEST_APP
            service.observedWindowsHook = {
                listOf(ObservedWindow(
                    type = AccessibilityWindowInfo.TYPE_APPLICATION,
                    isActive = true,
                    packageName = currentFront,
                    nodes = emptyList(),
                ))
            }
            register("https://example.com", "com.example.browser")
            register("alipays://platformapi/startapp", "com.example.alipay")
            register("obot-test://tabs", AgentPackages.TEST_APP, "${AgentPackages.TEST_APP}.TestHomeActivity")
            val api = com.obot.app.api.OpenApiController(runtime)
            fun call(method: String, path: String, body: String = "") = api.handle(
                com.obot.app.api.ApiHttpRequest(
                    method = method,
                    path = path,
                    query = emptyMap(),
                    headers = emptyMap(),
                    body = body.toByteArray(),
                    remoteAddress = "127.0.0.1",
                ),
            )

            val devWeb = runtime.openUrl("https://example.com")
            assertFalse(devWeb.allowed)
            assertTrue(devWeb.reason.contains("禁止打开网页"))
            assertTrue("DEV_TEST 网页拒绝不得启动 Activity", shadowApp.nextStartedActivity == null)

            val devThirdParty = runtime.openUrl("alipays://platformapi/startapp")
            assertFalse(devThirdParty.allowed)
            assertTrue(devThirdParty.reason.contains("接收应用不在当前作用域允许范围"))
            assertTrue(shadowApp.nextStartedActivity == null)

            listOf(
                "file:///data/local/tmp/x",
                "content://com.example/x",
                "intent://x#Intent;end",
                "javascript:alert(1)",
                "tel:10086",
            ).forEach { uri ->
                val denied = runtime.openUrl(uri)
                assertFalse("危险协议必须拒绝：$uri", denied.allowed)
                val openHttp = call("POST", "/v1/actions/open_url", """{"uri":"$uri"}""")
                assertEquals("open_url 危险协议 HTTP 状态：$uri", 403, openHttp.status)
                assertEquals("URL_NOT_ALLOWED", openHttp.json!!.getString("error_code"))

                val launchHttp = call("POST", "/v1/actions/launch", """{"package":"$uri"}""")
                assertEquals("launch 危险协议 HTTP 状态：$uri", 403, launchHttp.status)
                assertEquals("RISK_BLOCKED", launchHttp.json!!.getString("error_code"))

                val batchOpen = call(
                    "POST",
                    "/v1/actions/batch",
                    org.json.JSONObject().put(
                        "steps",
                        org.json.JSONArray().put(org.json.JSONObject().put("action", "open_url").put("uri", uri)),
                    ).toString(),
                )
                assertEquals(200, batchOpen.status)
                assertFalse(batchOpen.json!!.getBoolean("ok"))
                assertEquals("URL_NOT_ALLOWED", batchOpen.json!!.getString("error_code"))

                val batchLaunch = call(
                    "POST",
                    "/v1/actions/batch",
                    org.json.JSONObject().put(
                        "steps",
                        org.json.JSONArray().put(org.json.JSONObject().put("action", "launch").put("package", uri)),
                    ).toString(),
                )
                assertEquals(200, batchLaunch.status)
                assertFalse(batchLaunch.json!!.getBoolean("ok"))
                assertEquals("RISK_BLOCKED", batchLaunch.json!!.getString("error_code"))
            }
            assertTrue("危险协议全入口拒绝不得启动任何 Activity", shadowApp.nextStartedActivity == null)

            val devTestLink = runtime.openUrl("obot-test://tabs")
            assertTrue(devTestLink.reason, devTestLink.ok)
            assertEquals(AgentPackages.TEST_APP, devTestLink.foregroundPackage)
            assertEquals(
                AgentPackages.TEST_APP,
                shadowApp.nextStartedActivity?.component?.packageName,
            )

            val missing = runtime.execute(AgentAction.Launch("com.does.not.exist.xyz"))
            assertFalse(missing.ok)
            assertEquals(com.obot.app.agent.ActionErrorCode.LAUNCH_FAILED, missing.error?.code)
            assertTrue(shadowApp.nextStartedActivity == null)

            val thirdPartyComponent = android.content.ComponentName("com.tencent.mm", "com.tencent.mm.MainActivity")
            manager.addActivityIfNotPresent(thirdPartyComponent)
            manager.addIntentFilterForActivity(
                thirdPartyComponent,
                android.content.IntentFilter(android.content.Intent.ACTION_MAIN).apply {
                    addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                },
            )
            val blocked = runtime.execute(AgentAction.Launch("com.tencent.mm"))
            assertFalse(blocked.ok)
            assertEquals(com.obot.app.agent.ActionErrorCode.RISK_BLOCKED, blocked.error?.code)
            assertTrue("DEV_TEST 围栏拒绝不得启动第三方应用", shadowApp.nextStartedActivity == null)

            // 中文别名/应用名启动 + 前景失配生产链路（testapp 已安装）。
            val testAppComponent = android.content.ComponentName(AgentPackages.TEST_APP, "${AgentPackages.TEST_APP}.MainActivity")
            manager.addActivityIfNotPresent(testAppComponent)
            manager.addIntentFilterForActivity(
                testAppComponent,
                android.content.IntentFilter(android.content.Intent.ACTION_MAIN).apply {
                    addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                },
            )
            val settingsComponent = android.content.ComponentName(AgentPackages.SETTINGS, "${AgentPackages.SETTINGS}.Settings")
            manager.addActivityIfNotPresent(settingsComponent)
            manager.addIntentFilterForActivity(
                settingsComponent,
                android.content.IntentFilter(android.content.Intent.ACTION_MAIN).apply {
                    addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                },
            )
            currentFront = AgentPackages.SETTINGS
            val chineseName = call("POST", "/v1/actions/launch", """{"package":"设置"}""")
            assertEquals(chineseName.json.toString(), 200, chineseName.status)
            assertEquals(AgentPackages.SETTINGS, chineseName.json!!.getString("foreground_package"))
            assertEquals(AgentPackages.SETTINGS, shadowApp.nextStartedActivity?.component?.packageName)

            currentFront = "android"
            val mismatch = call("POST", "/v1/actions/launch", """{"package":"${AgentPackages.TEST_APP}"}""")
            assertEquals(400, mismatch.status)
            assertEquals("LAUNCH_FAILED", mismatch.json!!.getString("error_code"))
            assertEquals("android", mismatch.json!!.getString("foreground_package"))
            assertTrue(mismatch.json!!.getString("detail").contains("android"))

            currentFront = AgentPackages.TEST_APP
            val landed = call("POST", "/v1/actions/launch", """{"package":"${AgentPackages.TEST_APP}"}""")
            assertEquals(200, landed.status)
            assertEquals(AgentPackages.TEST_APP, landed.json!!.getString("foreground_package"))

            val batchLanded = call(
                "POST",
                "/v1/actions/batch",
                """{"steps":[{"action":"launch","package":"${AgentPackages.TEST_APP}"}]}""",
            )
            assertEquals(200, batchLanded.status)
            assertEquals(
                AgentPackages.TEST_APP,
                batchLanded.json!!.getJSONArray("steps").getJSONObject(0).getString("foreground_package"),
            )

            store.saveConfig(com.obot.app.agent.AgentConfig(scopeMode = com.obot.app.agent.AgentScopeMode.DAILY))
            currentFront = "com.example.browser"
            val dailyWeb = runtime.openUrl("https://example.com")
            assertTrue(dailyWeb.reason, dailyWeb.ok)
            assertEquals("com.example.browser", dailyWeb.foregroundPackage)
            assertEquals("com.example.browser", shadowApp.nextStartedActivity?.component?.packageName)
        } finally {
            com.obot.app.agent.StandaloneAgentHost.scopeModeProvider = null
            service.observedWindowsHook = null
            service.stopSharing()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `on-demand frame source captures zero frames while idle, paces shots, and returns to zero after stop`() {
        var shotCalls = 0
        val clock = AtomicLong(1_000L)
        val stop = HardStopController { clock.get() }
        val source = OnDemandFrameSource(
            captureOneShot = {
                shotCalls++
                CaptureShotResult.Success(
                    jpegBase64 = "ZmFrZQ==",
                    digest = "digest-$shotCalls",
                    capturedAtMs = clock.get(),
                )
            },
            canCapture = { true },
            stop = stop,
            clockMs = { clock.get() },
            sleeper = { ms -> clock.addAndGet(ms) },
            minIntervalMs = 360L,
        )

        clock.addAndGet(60_000L)
        assertEquals(0, shotCalls)
        assertEquals(0L, source.captureCount)

        val f1 = source.latest()
        assertNotNull(f1)
        assertEquals(1L, f1!!.seq)
        assertEquals(1, shotCalls)

        val beforeWait = clock.get()
        val f2 = source.waitNewerThan(f1.seq, 2_000L)
        assertNotNull(f2)
        assertEquals(2L, f2!!.seq)
        assertEquals(2, shotCalls)
        assertTrue("相邻按需取帧应遵守最小间隔 >=360ms", clock.get() - beforeWait >= 360L)

        stop.trigger()
        assertNull(source.latest())
        assertNull(source.waitNewerThan(f2.seq, 2_000L))
        assertEquals(2, shotCalls)
    }

    @Test
    fun `rate limited screenshot retries in interruptible slices and resets secure flag on subsequent success`() {
        val clock = AtomicLong(10_000L)
        val stop = HardStopController { clock.get() }
        val responses = ArrayDeque(
            listOf(
                CaptureShotResult.SecureBlocked(),
                CaptureShotResult.RateLimited,
                CaptureShotResult.Success("b2s=", "d-ok", 10_800L),
            )
        )
        val sleepSlices = mutableListOf<Long>()
        val source = OnDemandFrameSource(
            captureOneShot = { responses.removeFirst() },
            canCapture = { true },
            stop = stop,
            clockMs = { clock.get() },
            sleeper = { ms ->
                sleepSlices.add(ms)
                clock.addAndGet(ms)
            },
            minIntervalMs = 360L,
            rateLimitBackoffMs = 400L,
        )

        assertNull(source.latest())
        assertTrue("FLAG_SECURE 应置位 lastFrameSecure", source.lastFrameSecure)

        val frame = source.latest()
        assertNotNull(frame)
        assertFalse("后续成功取帧应清除 lastFrameSecure 标志", source.lastFrameSecure)
        assertTrue("应实际发生退避分片睡眠", sleepSlices.isNotEmpty())
        assertTrue("退避睡眠应分片以便急停快速打断", sleepSlices.all { it <= 50L })
        assertEquals("d-ok", frame!!.digest)
    }

    @Test
    fun `real accessibility service captureOnDemandShot updates counter, classifies errors 3 and 6, and handles timeout`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            shadowOf(Looper.getMainLooper()).idle()

            // 空闲独立待命期零截图
            service.startStandaloneStandby()
            assertEquals(StandbyMode.STANDALONE, ObotAccessibilityService.state.value.standbyMode)
            assertEquals(0L, ObotAccessibilityService.state.value.onDemandCaptures)

            // 错误码分类：3 -> RateLimited，6 -> SecureBlocked
            assertEquals(CaptureShotResult.RateLimited, service.classifyScreenshotError(3))
            val blockedError = service.classifyScreenshotError(6)
            assertTrue(blockedError is CaptureShotResult.SecureBlocked)
            assertNotNull("SecureBlocked 必须携带捕获当时令牌", (blockedError as CaptureShotResult.SecureBlocked).windowToken)
            assertTrue(service.classifyScreenshotError(1) is CaptureShotResult.Failed)

            // 单次按需截图成功：计数递增
            service.onDemandShotHook = { cb ->
                cb(CaptureShotResult.Success("ZmFrZQ==", "hash-1", 123L, width = 1440, height = 3120))
            }
            val ok = service.captureOnDemandShot(timeoutMs = 500L)
            assertTrue(ok is CaptureShotResult.Success)
            val okShot = ok as CaptureShotResult.Success
            assertEquals(1440, okShot.width)
            assertEquals(3120, okShot.height)
            assertEquals(1L, service.onDemandCaptureCount())
            assertEquals(1L, ObotAccessibilityService.state.value.onDemandCaptures)

            // OnDemandFrameSource 将真实截图宽高透传到 AgentFrame
            val source = OnDemandFrameSource(
                captureOneShot = { CaptureShotResult.Success("ZmFrZQ==", "hash-2", 456L, width = 1440, height = 3120) },
                canCapture = { true },
                stop = HardStopController(),
                minIntervalMs = 0L,
            )
            val frame = source.latest()
            assertNotNull(frame)
            assertEquals(1440, frame!!.width)
            assertEquals(3120, frame.height)

            // 超时路径返回 Failed 且不递增计数
            service.onDemandShotHook = { _ -> /* 不回调模拟超时 */ }
            val timedOut = service.captureOnDemandShot(timeoutMs = 30L)
            assertTrue(timedOut is CaptureShotResult.Failed)
            assertEquals(1L, service.onDemandCaptureCount())
        } finally {
            service.onDemandShotHook = null
            service.stopSharing()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `secure frame state comes from the capture provider for both screenshot modes`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            shadowOf(Looper.getMainLooper()).idle()
            service.observedWindowsHook = {
                listOf(
                    ObservedWindow(
                        type = AccessibilityWindowInfo.TYPE_APPLICATION,
                        isActive = true,
                        packageName = AgentPackages.TEST_APP,
                        nodes = listOf(
                            ObservedNode(
                                label = "首页",
                                bounds = Rect(100, 200, 400, 320),
                                clickable = true,
                                editable = false,
                                password = false,
                            ),
                        ),
                    ),
                )
            }
            val app = org.robolectric.RuntimeEnvironment.getApplication()
            val apiRuntime = com.obot.app.api.StandaloneOpenApiRuntime(
                app,
                com.obot.app.agent.LocalAgentStore(app, com.obot.app.agent.InMemorySecretStore()),
            )

            // 上一次捕获命中受保护窗口：即使本次不请求截图，secure_frame 也应如实为 true。
            service.onDemandShotHook = { cb -> cb(CaptureShotResult.SecureBlocked()) }
            val blockedShot = service.captureOnDemandShot(timeoutMs = 500L)
            assertTrue(blockedShot is CaptureShotResult.SecureBlocked)
            assertNotNull((blockedShot as CaptureShotResult.SecureBlocked).windowToken)
            assertEquals(CaptureShotResult.SecureBlocked(), blockedShot.copy(windowToken = null))
            assertTrue(service.isLastCaptureSecure())
            val withoutShot = apiRuntime.observation(includeScreenshot = false)
            assertTrue(withoutShot.getBoolean("secure_frame"))
            assertTrue(withoutShot.isNull("screenshot_base64"))
            val hostWithoutShot = com.obot.app.agent.StandaloneAgentHost.captureObservation(
                includeScreenshot = false,
                allowProtectedFields = true,
            )
            assertTrue(hostWithoutShot.secureFrame)

            // 成功捕获后标志清除；请求截图的组合同样如实。
            service.onDemandShotHook = { cb ->
                cb(CaptureShotResult.Success("ZmFrZQ==", "hash-ok", 1L, width = 1080, height = 2400))
            }
            assertTrue(service.captureOnDemandShot(timeoutMs = 500L) is CaptureShotResult.Success)
            assertFalse(service.isLastCaptureSecure())
            val withShot = apiRuntime.observation(includeScreenshot = true)
            assertFalse(withShot.getBoolean("secure_frame"))
            val hostWithShot = com.obot.app.agent.StandaloneAgentHost.captureObservation(
                includeScreenshot = true,
                allowProtectedFields = true,
            )
            assertFalse(hostWithShot.secureFrame)

            // 本次请求截图且命中受保护窗口：独立布尔为 true，错误文案仅作描述不参与推导。
            service.onDemandShotHook = { cb -> cb(CaptureShotResult.SecureBlocked()) }
            val blockedWithShot = com.obot.app.agent.StandaloneAgentHost.captureObservation(
                includeScreenshot = true,
                allowProtectedFields = true,
            )
            assertTrue(blockedWithShot.secureFrame)
            assertEquals("受保护窗口禁止截图", blockedWithShot.screenshotError)

            // 前台切到其他应用后，陈旧的受保护标志不得继续冒充当前窗口状态。
            service.observedWindowsHook = {
                listOf(
                    ObservedWindow(
                        type = AccessibilityWindowInfo.TYPE_APPLICATION,
                        isActive = true,
                        packageName = "com.example.other",
                        nodes = listOf(
                            ObservedNode(
                                label = "其他页面",
                                bounds = Rect(100, 200, 400, 320),
                                clickable = true,
                                editable = false,
                                password = false,
                            ),
                        ),
                    ),
                )
            }
            assertFalse(service.isLastCaptureSecure())
            val afterSwitch = com.obot.app.agent.StandaloneAgentHost.captureObservation(
                includeScreenshot = false,
                allowProtectedFields = true,
            )
            assertFalse(afterSwitch.secureFrame)
        } finally {
            service.onDemandShotHook = null
            service.observedWindowsHook = null
            service.stopSharing()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `atomic host action reports typed busy and risk blocked error codes`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        var windowPackage = AgentPackages.TEST_APP
        var passwordNode = false
        try {
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            shadowOf(Looper.getMainLooper()).idle()
            service.observedWindowsHook = {
                listOf(
                    ObservedWindow(
                        type = AccessibilityWindowInfo.TYPE_APPLICATION,
                        isActive = true,
                        packageName = windowPackage,
                        nodes = listOf(
                            ObservedNode(
                                label = "页面",
                                bounds = Rect(100, 200, 400, 320),
                                clickable = true,
                                editable = passwordNode,
                                password = passwordNode,
                            ),
                        ),
                    ),
                )
            }
            val host = com.obot.app.agent.StandaloneAgentHost

            // BUSY：执行槽被占用时回类型化错误码，不依赖 reason 文案。
            val atomicField = host::class.java.getDeclaredField("atomicRunning").apply { isAccessible = true }
            val atomicRunning = atomicField.get(host) as java.util.concurrent.atomic.AtomicBoolean
            atomicRunning.set(true)
            try {
                val busy = host.executeAtomicAction(AgentAction.Tap(10, 20), riskGuardEnabled = true)
                assertFalse(busy.ok)
                assertEquals(com.obot.app.agent.ActionErrorCode.BUSY, busy.error?.code)
            } finally {
                atomicRunning.set(false)
            }

            // RISK_BLOCKED（密码框风险）：宿主风控分支构造的类型化错误码。
            windowPackage = "com.tencent.mm"
            passwordNode = true
            val risk = host.executeAtomicAction(AgentAction.Tap(10, 20), riskGuardEnabled = true)
            assertFalse(risk.ok)
            assertEquals(com.obot.app.agent.ActionErrorCode.RISK_BLOCKED, risk.error?.code)
            assertTrue(risk.reason.contains("密码"))

            // RISK_BLOCKED（自身界面）：普通窗口下对助手自身界面的原子动作被类型化拒绝。
            windowPackage = AgentPackages.SELF_APP
            passwordNode = false
            val self = host.executeAtomicAction(AgentAction.Tap(10, 20), riskGuardEnabled = true)
            assertFalse(self.ok)
            assertEquals(com.obot.app.agent.ActionErrorCode.RISK_BLOCKED, self.error?.code)
            assertTrue(self.reason.contains("自身界面"))
        } finally {
            service.observedWindowsHook = null
            com.obot.app.agent.StandaloneAgentHost.resetForTest()
            service.stopSharing()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `dev test fence atomic action reports typed risk blocked`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            shadowOf(Looper.getMainLooper()).idle()
            service.observedWindowsHook = {
                listOf(
                    ObservedWindow(
                        type = AccessibilityWindowInfo.TYPE_APPLICATION,
                        isActive = true,
                        packageName = "com.tencent.mm",
                        nodes = listOf(
                            ObservedNode(
                                label = "页面",
                                bounds = Rect(100, 200, 400, 320),
                                clickable = true,
                                editable = false,
                                password = false,
                            ),
                        ),
                    ),
                )
            }
            val host = com.obot.app.agent.StandaloneAgentHost
            host.scopeModeProvider = { com.obot.app.agent.AgentScopeMode.DEV_TEST }
            val result = host.executeAtomicAction(AgentAction.Tap(10, 20), riskGuardEnabled = false)
            assertFalse(result.ok)
            assertEquals(
                com.obot.app.agent.ActionErrorCode.RISK_BLOCKED,
                result.error?.code,
            )
            assertFalse(result.error?.retryable ?: true)
            assertTrue(result.reason.contains("开发测试模式"))
            assertTrue(result.reason.contains("com.tencent.mm"))
        } finally {
            com.obot.app.agent.StandaloneAgentHost.scopeModeProvider = null
            service.observedWindowsHook = null
            com.obot.app.agent.StandaloneAgentHost.resetForTest()
            service.stopSharing()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    // Retired in t057 (AC-001): `runtime with real on-demand source blocks as risk on FLAG_SECURE and stops capturing after finish`
    // asserted the pre-t057 double-capture-per-step count (`3L` captures for 1 Tap + Finish).
    // Replaced below by `runtime with on-demand source reuses readback frame, blocks on FLAG_SECURE, and stops cleanly`
    // and `HarnessObservationTriageTest`.

    @Test
    fun `runtime with on-demand source reuses readback frame, blocks on FLAG_SECURE, and stops cleanly`() {
        val clock = AtomicLong(1_000L)
        val stop = HardStopController { clock.get() }
        val shots = ArrayDeque(
            listOf(
                CaptureShotResult.Success("f1", "d1", 1_000L),
                CaptureShotResult.Success("f2", "d2", 1_500L),
            )
        )
        val source = OnDemandFrameSource(
            captureOneShot = { shots.removeFirst() },
            canCapture = { true },
            stop = stop,
            clockMs = { clock.get() },
            sleeper = { clock.addAndGet(it) },
            minIntervalMs = 360L,
        )
        val observer = object : com.obot.app.agent.UiObserver {
            override fun snapshot() = com.obot.app.agent.UiSnapshot(
                foregroundPackage = AgentPackages.TEST_APP,
                secureFrame = source.lastFrameSecure,
                allowedPackage = true,
            )

            override fun elements(): List<String> = listOf("提交")
        }
        val actions = ArrayDeque(listOf(AgentAction.Tap(500, 300), AgentAction.Finish))
        val feedback = mutableListOf<String>()
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 4, stuckThreshold = 3, frameTimeoutMs = 1_000L),
            frames = source,
            observer = observer,
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ): Decision = Decision(action = actions.removeFirst(), reply = "完成", frameSeq = frame.seq)
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction) = ExecutionResult(true)
                override fun releaseAll() = Unit
            },
            feedback = object : AgentFeedback {
                override fun notify(message: String) { feedback.add(message) }
            },
            stop = stop,
        )

        assertEquals(0L, source.captureCount)
        val result = runtime.run("完成测试任务")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, result.status)
        assertEquals(2L, source.captureCount)
        // 任务结束后不再发生截图
        clock.addAndGet(60_000L)
        assertEquals(2L, source.captureCount)

        // FLAG_SECURE 场景：必须以 STATUS_BLOCKED_RISK 停止并播报提醒，而非静默 stale
        val secureSource = OnDemandFrameSource(
            captureOneShot = { CaptureShotResult.SecureBlocked() },
            canCapture = { true },
            stop = HardStopController { clock.get() },
            clockMs = { clock.get() },
            sleeper = { clock.addAndGet(it) },
        )
        val secureFeedback = mutableListOf<String>()
        val secureRuntime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 2, stuckThreshold = 2, frameTimeoutMs = 500L),
            frames = secureSource,
            observer = object : com.obot.app.agent.UiObserver {
                override fun snapshot() = com.obot.app.agent.UiSnapshot(
                    foregroundPackage = AgentPackages.TEST_APP,
                    secureFrame = secureSource.lastFrameSecure,
                    allowedPackage = true,
                )

                override fun elements(): List<String> = emptyList()
            },
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ) = Decision(action = AgentAction.Finish)
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction) = ExecutionResult(true)
                override fun releaseAll() = Unit
            },
            feedback = object : AgentFeedback {
                override fun notify(message: String) { secureFeedback.add(message) }
            },
            stop = HardStopController(),
        )
        val blocked = secureRuntime.run("查看受保护页")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_RISK, blocked.status)
        assertTrue(blocked.blockedReason.contains("FLAG_SECURE"))
        assertTrue(secureFeedback.any { it.contains("请本人操作") })

        // 取帧期间触发急停返回 null 时，runtime 必须识别为 STATUS_STOPPED 而非 blocked_stale
        val stopForNull = HardStopController()
        val stoppingSource = OnDemandFrameSource(
            captureOneShot = {
                stopForNull.trigger()
                CaptureShotResult.Failed("stopped_during_capture")
            },
            canCapture = { true },
            stop = stopForNull,
        )
        val stoppedRun = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 3, stuckThreshold = 2),
            frames = stoppingSource,
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(AgentPackages.TEST_APP, allowedPackage = true)
                override fun elements(): List<String> = emptyList()
            },
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ): Decision = Decision(action = AgentAction.Finish)
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction): ExecutionResult = ExecutionResult(true)
                override fun releaseAll() = Unit
            },
            feedback = object : AgentFeedback {
                override fun notify(message: String) = Unit
            },
            stop = stopForNull,
        ).run("急停测试")
        assertEquals(LocalAgentRuntime.STATUS_STOPPED, stoppedRun.status)
    }

    @Test
    fun `real AccessibilityUiObserver handles null service, transition retries and window snapshot extraction`() {
        val nullObserver = AccessibilityUiObserver(serviceProvider = { null })
        val nullSnap = nullObserver.snapshot()
        assertEquals("", nullSnap.foregroundPackage)
        assertFalse(nullSnap.allowedPackage)
        assertTrue(nullObserver.elements().isEmpty())

        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            val sleepCalls = mutableListOf<Long>()
            val observer = AccessibilityUiObserver(
                serviceProvider = { service },
                secureFrameProvider = { true },
                transitionRetries = 2,
                transitionRetryDelayMs = 10L,
                sleeper = { sleepCalls.add(it) },
            )
            val snap = observer.snapshot()
            assertTrue(snap.secureFrame)
            assertEquals("过渡空窗应触发有限次重试", listOf(10L, 10L), sleepCalls)

            // 通过 Robolectric ShadowAccessibilityService 注入真实 AccessibilityNodeInfo 树验证 readWindowFromRoot()/elements()
            fun installTestWindow() {
                val root = AccessibilityNodeInfo.obtain().apply {
                    packageName = AgentPackages.TEST_APP
                    text = "提交表单"
                    isClickable = true
                    setBoundsInScreen(Rect(20, 40, 200, 120))
                }
                val pwdChild = AccessibilityNodeInfo.obtain().apply {
                    packageName = AgentPackages.TEST_APP
                    text = "secret-pwd"
                    isEditable = true
                    isPassword = true
                    setBoundsInScreen(Rect(20, 140, 200, 220))
                }
                shadowOf(root).addChild(pwdChild)
                val win = AccessibilityWindowInfo.obtain()
                shadowOf(win).apply {
                    setType(AccessibilityWindowInfo.TYPE_APPLICATION)
                    setActive(true)
                    setRoot(root)
                }
                shadowOf(service).setWindows(listOf(win))
            }
            installTestWindow()
            val treeObserver = AccessibilityUiObserver(serviceProvider = { service })
            val treeSnap = treeObserver.snapshot()
            assertEquals(AgentPackages.TEST_APP, treeSnap.foregroundPackage)
            assertTrue(treeSnap.allowedPackage)
            assertTrue(treeSnap.passwordField)
            installTestWindow()
            val treeElements = treeObserver.elements()
            assertTrue("elements() 应读取真实节点树标签: $treeElements", treeElements.any { it.contains("提交表单") })
            assertTrue("密码框文本必须脱敏为 ***: $treeElements", treeElements.any { it.contains("密码框:***") } && treeElements.none { it.contains("secret-pwd") })
        } finally {
            controller.destroy()
        }

        val windows = listOf(
            ObservedWindow(
                type = AccessibilityWindowInfo.TYPE_SYSTEM,
                isActive = false,
                packageName = "com.android.systemui",
                nodes = emptyList(),
            ),
            ObservedWindow(
                type = AccessibilityWindowInfo.TYPE_APPLICATION,
                isActive = true,
                packageName = AgentPackages.TEST_APP,
                nodes = listOf(
                    ObservedNode("提交表单", Rect(68, 674, 1012, 809), clickable = true, editable = false, password = false),
                    ObservedNode("密码", Rect(68, 215, 1012, 339), clickable = true, editable = true, password = true),
                ),
            ),
        )
        val snapshot = buildUiSnapshot(windows = windows, locked = false, secureFrame = false)
        assertEquals(AgentPackages.TEST_APP, snapshot.foregroundPackage)
        assertTrue(snapshot.passwordField)
        assertTrue(snapshot.allowedPackage)

        val summary = summarizeWindowElements(windows, 1080, 2400)
        assertTrue(summary.any { it.contains("提交表单") })
        assertTrue(summary.none { it.contains("com.android.systemui") })
    }

    @Test
    fun `secure frame survives dynamic content refresh on same page and clears on same-package activity or window transition`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        var dynamicText = "倒计时 9s"
        try {
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            shadowOf(Looper.getMainLooper()).idle()
            service.observedWindowsHook = {
                listOf(
                    ObservedWindow(
                        type = AccessibilityWindowInfo.TYPE_APPLICATION,
                        isActive = true,
                        packageName = AgentPackages.TEST_APP,
                        nodes = listOf(
                            ObservedNode(
                                label = dynamicText,
                                bounds = Rect(100, 300, 900, 420),
                                clickable = false,
                                editable = false,
                                password = false,
                            ),
                        ),
                    ),
                )
            }
            service.onAccessibilityEvent(
                android.view.accessibility.AccessibilityEvent.obtain(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                    packageName = AgentPackages.TEST_APP
                    className = "com.obot.testapp.SecureActivity"
                },
            )
            service.onDemandShotHook = { cb -> cb(CaptureShotResult.SecureBlocked()) }
            assertTrue(service.captureOnDemandShot(timeoutMs = 500L) is CaptureShotResult.SecureBlocked)
            assertTrue(service.isLastCaptureSecure())

            // 1) 同页动态倒计时/内容更新不清除受保护态（不误把内容签名变化当离页）。
            dynamicText = "倒计时 8s"
            service.onAccessibilityEvent(
                android.view.accessibility.AccessibilityEvent.obtain(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
                    packageName = AgentPackages.TEST_APP
                    className = "android.widget.TextView"
                },
            )
            assertTrue("同页倒计时更新不得提前清零 secure_frame", service.isLastCaptureSecure())
            assertTrue(
                com.obot.app.agent.StandaloneAgentHost.captureObservation(
                    includeScreenshot = false,
                    allowProtectedFields = true,
                ).secureFrame,
            )

            // 2) 退回同包内普通页面（TYPE_WINDOW_STATE_CHANGED 到不同 Activity）立即复位，无需再调截图。
            service.onAccessibilityEvent(
                android.view.accessibility.AccessibilityEvent.obtain(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                    packageName = AgentPackages.TEST_APP
                    className = "com.obot.testapp.TestHomeActivity"
                },
            )
            assertFalse("同包切换界面后 secure_frame 必须立即复位", service.isLastCaptureSecure())
            assertFalse(
                com.obot.app.agent.StandaloneAgentHost.captureObservation(
                    includeScreenshot = false,
                    allowProtectedFields = true,
                ).secureFrame,
            )

            // 3) 离包再返回原包普通页面也保持清零（不得只临时掩盖、切回后又复活）。
            service.onAccessibilityEvent(
                android.view.accessibility.AccessibilityEvent.obtain(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                    packageName = AgentPackages.TEST_APP
                    className = "com.obot.testapp.SecureActivity"
                },
            )
            assertTrue(service.captureOnDemandShot(timeoutMs = 500L) is CaptureShotResult.SecureBlocked)
            assertTrue(service.isLastCaptureSecure())
            service.observedWindowsHook = {
                listOf(ObservedWindow(AccessibilityWindowInfo.TYPE_APPLICATION, true, "com.example.other", emptyList()))
            }
            assertFalse(service.isLastCaptureSecure())
            service.observedWindowsHook = {
                listOf(ObservedWindow(AccessibilityWindowInfo.TYPE_APPLICATION, true, AgentPackages.TEST_APP, emptyList()))
            }
            assertFalse("离包切换并切回原包后不得恢复陈旧的 secure_frame", service.isLastCaptureSecure())
        } finally {
            service.onDemandShotHook = null
            service.observedWindowsHook = null
            service.stopSharing()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `windowId change and frame source window token reset secure state without content signature false positives`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        var winId = 101
        var label = "倒计时 10s"
        try {
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            shadowOf(Looper.getMainLooper()).idle()
            service.observedWindowsHook = {
                listOf(
                    ObservedWindow(
                        type = AccessibilityWindowInfo.TYPE_APPLICATION,
                        isActive = true,
                        packageName = AgentPackages.TEST_APP,
                        nodes = listOf(ObservedNode(label, Rect(0, 0, 500, 100), false, false, false)),
                        windowId = winId,
                    ),
                )
            }
            service.onDemandShotHook = { cb -> cb(CaptureShotResult.SecureBlocked()) }
            val frameSource = OnDemandFrameSource(
                captureOneShot = { service.captureOnDemandShot(timeoutMs = 500L) },
                canCapture = { true },
                stop = HardStopController(),
                minIntervalMs = 0L,
                windowTokenProvider = { service.currentSecureWindowToken() },
            )
            assertNull(frameSource.latest())
            assertTrue(service.isLastCaptureSecure())
            assertTrue(frameSource.lastFrameSecure)

            label = "倒计时 9s"
            assertTrue("同 windowId 文本变化时两处受保护状态均不得复位", service.isLastCaptureSecure())
            assertTrue(frameSource.lastFrameSecure)

            winId = 102
            assertFalse("windowId 变更代表真切窗，必须立即清零", service.isLastCaptureSecure())
            assertFalse("OnDemandFrameSource 也必须随窗口变更自动清零", frameSource.lastFrameSecure)
        } finally {
            service.onDemandShotHook = null
            service.observedWindowsHook = null
            service.stopSharing()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun `window state subscription real window token null-cls guard transient tolerance and round-trip epoch sync`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            shadowOf(Looper.getMainLooper()).idle()
            val configuredInfo = service.configureServiceInfo(android.accessibilityservice.AccessibilityServiceInfo())
            assertTrue(
                "onServiceConnected 必须显式订阅 TYPE_WINDOW_STATE_CHANGED",
                (configuredInfo.eventTypes and android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) != 0,
            )

            // 验证 XML 配置亦显式声明 typeWindowStateChanged（不依赖系统默认 0）。
            val xml = java.io.File("src/main/res/xml/accessibility_service_config.xml")
                .takeIf { it.exists() }
                ?: java.io.File("src/app/src/main/res/xml/accessibility_service_config.xml")
            assertTrue("accessibility_service_config.xml 存在且声明 typeWindowStateChanged", xml.readText().contains("typeWindowStateChanged"))

            // 不注入 observedWindowsHook，直接经 ShadowAccessibilityService.setWindows() 验证 currentSecureWindowToken()。
            fun installRealWindow(pkg: String, winId: Int) {
                val root = android.view.accessibility.AccessibilityNodeInfo.obtain().apply {
                    packageName = pkg
                    text = "受保护页"
                    setBoundsInScreen(android.graphics.Rect(0, 0, 1080, 2400))
                }
                val win = AccessibilityWindowInfo.obtain()
                shadowOf(win).apply {
                    setType(AccessibilityWindowInfo.TYPE_APPLICATION)
                    setActive(true)
                    setId(winId)
                    setBoundsInScreen(android.graphics.Rect(0, 0, 1080, 2400))
                    setRoot(root)
                }
                shadowOf(service).setWindows(listOf(win))
            }

            installRealWindow(AgentPackages.TEST_APP, 201)
            val realToken = service.currentSecureWindowToken()
            assertEquals(AgentPackages.TEST_APP, realToken.packageName)
            assertEquals(201, realToken.windowId)

            // captured.activityClassName == null 时，同页收到同包 TYPE_WINDOW_STATE_CHANGED 不得误清安全态。
            service.onDemandShotHook = { cb -> cb(CaptureShotResult.SecureBlocked()) }
            val frameSource = OnDemandFrameSource(
                captureOneShot = { service.captureOnDemandShot(timeoutMs = 500L) },
                canCapture = { true },
                stop = HardStopController(),
                minIntervalMs = 0L,
                windowTokenProvider = { service.currentSecureWindowToken() },
            )
            assertNull(frameSource.latest())
            assertTrue(service.isLastCaptureSecure())
            assertTrue(frameSource.lastFrameSecure)

            service.onAccessibilityEvent(
                android.view.accessibility.AccessibilityEvent.obtain(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                    packageName = AgentPackages.TEST_APP
                    className = "com.obot.testapp.SecureActivity"
                },
            )
            assertTrue("captured.activityClassName 未知时，同安全页事件不得误清零", service.isLastCaptureSecure())
            assertTrue(frameSource.lastFrameSecure)

            // 同包切往普通 Activity，OnDemandFrameSource 也必须随事件协同清零。
            service.onAccessibilityEvent(
                android.view.accessibility.AccessibilityEvent.obtain(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                    packageName = AgentPackages.TEST_APP
                    className = "com.obot.testapp.TestHomeActivity"
                },
            )
            assertFalse(service.isLastCaptureSecure())
            assertFalse("同包 Activity 切换后 OnDemandFrameSource.lastFrameSecure 必须同步复位", frameSource.lastFrameSecure)

            // 离包切换到外部应用再返回原窗口（未在切离期轮询 lastFrameSecure），transitionEpoch 必须防止帧源黏滞。
            service.onAccessibilityEvent(
                android.view.accessibility.AccessibilityEvent.obtain(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                    packageName = AgentPackages.TEST_APP
                    className = "com.obot.testapp.SecureActivity"
                },
            )
            installRealWindow(AgentPackages.TEST_APP, 201)
            assertNull(frameSource.latest())
            assertTrue(service.isLastCaptureSecure())
            assertTrue(frameSource.lastFrameSecure)

            service.onAccessibilityEvent(
                android.view.accessibility.AccessibilityEvent.obtain(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                    packageName = "com.example.other"
                    className = "com.example.other.MainActivity"
                },
            )
            service.onAccessibilityEvent(
                android.view.accessibility.AccessibilityEvent.obtain(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                    packageName = AgentPackages.TEST_APP
                    className = "com.obot.testapp.SecureActivity"
                },
            )
            assertFalse(service.isLastCaptureSecure())
            assertFalse("跨应用往返复用同窗口返回普通态时 OnDemandFrameSource 不得黏滞", frameSource.lastFrameSecure)

            // 瞬态空窗口（pkg=null/cls=null）不得提前清掉有效的 OnDemandFrameSource 安全态。
            var returnTransientNull = false
            val epochSource = OnDemandFrameSource(
                captureOneShot = { CaptureShotResult.SecureBlocked() },
                canCapture = { true },
                stop = HardStopController(),
                minIntervalMs = 0L,
                windowTokenProvider = {
                    if (returnTransientNull) {
                        ObotAccessibilityService.SecureWindowToken(null, null, null, 0L)
                    } else {
                        ObotAccessibilityService.SecureWindowToken(AgentPackages.TEST_APP, 201, "com.obot.testapp.SecureActivity", 0L)
                    }
                },
            )
            assertNull(epochSource.latest())
            returnTransientNull = true
            assertTrue("瞬态空字段窗口不得提前清除受保护状态", epochSource.lastFrameSecure)
        } finally {
            service.onDemandShotHook = null
            service.observedWindowsHook = null
            service.stopSharing()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `pure secure capture transition resolves bind clear and none matrix`() {
        val baseToken = ObotAccessibilityService.SecureWindowToken(
            packageName = AgentPackages.TEST_APP,
            windowId = 7,
            activityClassName = null,
            transitionEpoch = 3L,
        )
        val state = SecureCaptureState(secure = true, window = baseToken, transitionEpoch = 3L)
        assertEquals(
            SecureCaptureTransition.None,
            resolveSecureCaptureTransition(SecureCaptureState(), AgentPackages.TEST_APP, "Cls"),
        )
        assertEquals(
            SecureCaptureTransition.None,
            resolveSecureCaptureTransition(SecureCaptureState(secure = true, window = null), AgentPackages.TEST_APP, "Cls"),
        )
        val bind = resolveSecureCaptureTransition(state, AgentPackages.TEST_APP, "Cls")
        assertTrue(bind is SecureCaptureTransition.BindActivityClass)
        assertEquals("Cls", (bind as SecureCaptureTransition.BindActivityClass).window.activityClassName)

        val knownClass = state.copy(window = baseToken.copy(activityClassName = "Cls"))
        assertEquals(
            SecureCaptureTransition.None,
            resolveSecureCaptureTransition(knownClass, AgentPackages.TEST_APP, "Cls"),
        )
        assertEquals(
            SecureCaptureTransition.None,
            resolveSecureCaptureTransition(knownClass, AgentPackages.TEST_APP, null),
        )
        assertEquals(
            SecureCaptureTransition.Clear,
            resolveSecureCaptureTransition(knownClass, AgentPackages.TEST_APP, "Other"),
        )
        assertEquals(
            SecureCaptureTransition.Clear,
            resolveSecureCaptureTransition(knownClass, "com.example.other", null),
        )
        assertEquals(
            SecureCaptureTransition.Clear,
            resolveSecureCaptureTransition(knownClass, "com.example.other", "Cls"),
        )
    }

    @Test
    fun `secure blocked carries capture token and stale epoch result never revives secure state`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            shadowOf(Looper.getMainLooper()).idle()
            service.observedWindowsHook = {
                listOf(
                    ObservedWindow(
                        type = AccessibilityWindowInfo.TYPE_APPLICATION,
                        isActive = true,
                        packageName = AgentPackages.TEST_APP,
                        nodes = emptyList(),
                        windowId = 201,
                    ),
                )
            }
            val token = service.currentSecureWindowToken()
            service.onDemandShotHook = { cb -> cb(CaptureShotResult.SecureBlocked(token)) }
            val first = service.captureOnDemandShot(timeoutMs = 500L)
            assertTrue(first is CaptureShotResult.SecureBlocked)
            assertEquals(token, (first as CaptureShotResult.SecureBlocked).windowToken)
            assertTrue(service.isLastCaptureSecure())

            service.observedWindowsHook = {
                listOf(
                    ObservedWindow(
                        type = AccessibilityWindowInfo.TYPE_APPLICATION,
                        isActive = true,
                        packageName = "com.example.other",
                        nodes = emptyList(),
                        windowId = 202,
                    ),
                )
            }
            assertFalse(service.isLastCaptureSecure())

            service.onDemandShotHook = { cb -> cb(CaptureShotResult.SecureBlocked(token)) }
            val stale = service.captureOnDemandShot(timeoutMs = 500L)
            assertTrue(stale is CaptureShotResult.SecureBlocked)
            assertEquals(token, (stale as CaptureShotResult.SecureBlocked).windowToken)
            assertFalse("切窗清态后陈旧纪元捕获结果不得复活安全态", service.isLastCaptureSecure())
        } finally {
            service.onDemandShotHook = null
            service.observedWindowsHook = null
            service.stopSharing()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `frame source uses carried blocked token and does not stick after epoch change following capture`() {
        val tokenA = ObotAccessibilityService.SecureWindowToken("com.demo", 1, "SecureActivity", 0L)
        val tokenB = ObotAccessibilityService.SecureWindowToken("com.demo", 1, "NormalActivity", 1L)
        var liveToken = tokenA
        var providerCalls = 0
        val source = OnDemandFrameSource(
            captureOneShot = {
                val carried = CaptureShotResult.SecureBlocked(tokenA)
                // 捕获返回结果后、帧源消费前主线程已切窗并推进纪元。
                liveToken = tokenB
                carried
            },
            canCapture = { true },
            stop = HardStopController(),
            minIntervalMs = 0L,
            windowTokenProvider = {
                providerCalls++
                liveToken
            },
        )
        assertNull(source.latest())
        assertEquals("SecureBlocked 已携带令牌时不得在捕获路径重查 provider", 0, providerCalls)
        assertFalse("捕获后页面切走不得把新令牌记作旧受保护窗口令牌", source.lastFrameSecure)
        assertEquals(1, providerCalls)
    }

    @Test
    fun `concurrent stale frame security read clears via CAS without erasing newer secure state`() {
        val tokenA = ObotAccessibilityService.SecureWindowToken("com.demo", 1, "SecureActivity", 0L)
        val tokenB = ObotAccessibilityService.SecureWindowToken("com.demo", 2, "NextSecureActivity", 1L)
        var liveToken = tokenA
        val responses = ArrayDeque(
            listOf(
                CaptureShotResult.SecureBlocked(tokenA),
                CaptureShotResult.SecureBlocked(tokenB),
            ),
        )
        val providerEntered = CountDownLatch(1)
        val releaseProvider = CountDownLatch(1)
        var blockFirstProvider = true
        val source = OnDemandFrameSource(
            captureOneShot = { responses.removeFirst() },
            canCapture = { true },
            stop = HardStopController(),
            minIntervalMs = 0L,
            windowTokenProvider = {
                if (blockFirstProvider) {
                    blockFirstProvider = false
                    providerEntered.countDown()
                    releaseProvider.await(2, TimeUnit.SECONDS)
                }
                liveToken
            },
        )
        assertNull(source.latest())
        val staleRead = AtomicReference<Boolean>()
        val reader = Thread { staleRead.set(source.lastFrameSecure) }
        try {
            reader.start()
            assertTrue("旧读取者应进入 provider 比较", providerEntered.await(2, TimeUnit.SECONDS))
            liveToken = tokenB
            assertNull(source.latest())
            releaseProvider.countDown()
            reader.join(2_000L)
            assertFalse("旧读取者不应卡死", reader.isAlive)
            assertFalse(staleRead.get())
            assertTrue("旧读取者清态不得覆盖并发发布的新安全态", source.lastFrameSecure)
        } finally {
            releaseProvider.countDown()
            reader.join(2_000L)
        }
    }

    @Test
    fun `ignored window events never clear secure capture state while valid state event preserves same page`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            shadowOf(Looper.getMainLooper()).idle()
            service.observedWindowsHook = {
                listOf(
                    ObservedWindow(
                        type = AccessibilityWindowInfo.TYPE_APPLICATION,
                        isActive = true,
                        packageName = AgentPackages.TEST_APP,
                        nodes = emptyList(),
                        windowId = 201,
                    ),
                )
            }
            service.onDemandShotHook = { cb -> cb(CaptureShotResult.SecureBlocked()) }
            assertTrue(service.captureOnDemandShot(timeoutMs = 500L) is CaptureShotResult.SecureBlocked)
            assertTrue(service.isLastCaptureSecure())

            val ignoredEvents = listOf(
                null,
                android.view.accessibility.AccessibilityEvent.obtain(
                    android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                ).apply {
                    packageName = AgentPackages.TEST_APP
                    className = "com.obot.testapp.SecureActivity"
                },
                android.view.accessibility.AccessibilityEvent.obtain(
                    android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                ).apply {
                    packageName = ""
                    className = "com.other.MainActivity"
                },
                android.view.accessibility.AccessibilityEvent.obtain(
                    android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                ).apply {
                    packageName = "com.android.inputmethod.latin"
                    className = "com.other.InputMethod"
                },
                android.view.accessibility.AccessibilityEvent.obtain(
                    android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                ).apply {
                    packageName = "com.android.systemui"
                    className = "android.widget.TextView"
                },
                android.view.accessibility.AccessibilityEvent.obtain(
                    android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                ).apply {
                    packageName = "com.example.other"
                    className = "android.widget.Toast"
                },
            )
            ignoredEvents.forEach { event ->
                service.onAccessibilityEvent(event)
                assertTrue("忽略事件 ${event?.eventType}/${event?.packageName}/${event?.className} 不得清除安全态", service.isLastCaptureSecure())
            }

            service.onAccessibilityEvent(
                android.view.accessibility.AccessibilityEvent.obtain(
                    android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                ).apply {
                    packageName = AgentPackages.TEST_APP
                    className = "com.obot.testapp.SecureActivity"
                },
            )
            assertTrue("同页有效窗口状态事件保持安全态", service.isLastCaptureSecure())
        } finally {
            service.onDemandShotHook = null
            service.observedWindowsHook = null
            service.stopSharing()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `window switch during secure capture does not mark new page secure for hook or all black bitmap`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        var activePkg = AgentPackages.TEST_APP
        var activeWindowId = 201
        try {
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            shadowOf(Looper.getMainLooper()).idle()
            service.observedWindowsHook = {
                listOf(
                    ObservedWindow(
                        type = AccessibilityWindowInfo.TYPE_APPLICATION,
                        isActive = true,
                        packageName = activePkg,
                        nodes = emptyList(),
                        windowId = activeWindowId,
                    ),
                )
            }
            service.onDemandShotHook = { cb -> cb(CaptureShotResult.SecureBlocked()) }
            assertTrue(service.captureOnDemandShot(timeoutMs = 500L) is CaptureShotResult.SecureBlocked)
            assertTrue(service.isLastCaptureSecure())

            // 捕获期间切到普通页面 B 并触发清态；返回的 SecureBlocked 必须携带开始捕获时的旧令牌。
            service.onDemandShotHook = { cb ->
                activePkg = "com.example.other"
                activeWindowId = 202
                service.onAccessibilityEvent(
                    android.view.accessibility.AccessibilityEvent.obtain(
                        android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                    ).apply {
                        packageName = activePkg
                        className = "com.example.other.MainActivity"
                    },
                )
                cb(CaptureShotResult.SecureBlocked())
            }
            val duringSwitch = service.captureOnDemandShot(timeoutMs = 500L)
            assertTrue(duringSwitch is CaptureShotResult.SecureBlocked)
            assertFalse("错误码/回调 SecureBlocked 期间切窗不得把新页面登记为安全态", service.isLastCaptureSecure())

            // 在新页面 B 重新建立安全态，再用全黑位图期间切窗到 C 验证同样的捕获令牌约束。
            service.onDemandShotHook = { cb -> cb(CaptureShotResult.SecureBlocked()) }
            assertTrue(service.captureOnDemandShot(timeoutMs = 500L) is CaptureShotResult.SecureBlocked)
            assertTrue(service.isLastCaptureSecure())

            activePkg = "com.example.third"
            activeWindowId = 203
            service.onDemandShotHook = null
            service.onDemandBitmapHook = {
                service.onAccessibilityEvent(
                    android.view.accessibility.AccessibilityEvent.obtain(
                        android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                    ).apply {
                        packageName = activePkg
                        className = "com.example.third.MainActivity"
                    },
                )
                android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
            }
            val black = service.captureOnDemandShot(timeoutMs = 500L, maxShortSidePx = 32, jpegQuality = 20)
            assertTrue(black is CaptureShotResult.SecureBlocked)
            assertFalse("全黑位图 SecureBlocked 期间切窗不得把新页面登记为安全态", service.isLastCaptureSecure())
        } finally {
            service.onDemandShotHook = null
            service.onDemandBitmapHook = null
            service.observedWindowsHook = null
            service.stopSharing()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `stale isLastCaptureSecure read cannot clear newer secure state registered while token resolution blocks`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        var activePkg = AgentPackages.TEST_APP
        var activeWindowId = 201
        val readerThread = AtomicReference<Thread?>()
        val providerEntered = CountDownLatch(1)
        val releaseProvider = CountDownLatch(1)
        try {
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            shadowOf(Looper.getMainLooper()).idle()
            service.observedWindowsHook = {
                if (Thread.currentThread() === readerThread.get()) {
                    providerEntered.countDown()
                    releaseProvider.await(2, TimeUnit.SECONDS)
                }
                listOf(
                    ObservedWindow(
                        type = AccessibilityWindowInfo.TYPE_APPLICATION,
                        isActive = true,
                        packageName = activePkg,
                        nodes = emptyList(),
                        windowId = activeWindowId,
                    ),
                )
            }
            service.onDemandShotHook = { cb -> cb(CaptureShotResult.SecureBlocked()) }
            assertTrue(service.captureOnDemandShot(timeoutMs = 500L) is CaptureShotResult.SecureBlocked)
            assertTrue(service.isLastCaptureSecure())

            activePkg = "com.example.other"
            activeWindowId = 202
            val staleResult = AtomicReference<Boolean>()
            val reader = Thread {
                readerThread.set(Thread.currentThread())
                staleResult.set(service.isLastCaptureSecure())
            }
            try {
                reader.start()
                assertTrue("旧读取者应进入窗口令牌解析", providerEntered.await(2, TimeUnit.SECONDS))
                // 主线程切窗清态后新页面 B 立即登记安全态。
                service.onAccessibilityEvent(
                    android.view.accessibility.AccessibilityEvent.obtain(
                        android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                    ).apply {
                        packageName = activePkg
                        className = "com.example.other.MainActivity"
                    },
                )
                val tokenB = service.currentSecureWindowToken()
                assertTrue(tokenB.transitionEpoch > 0L)
                service.onDemandShotHook = { cb -> cb(CaptureShotResult.SecureBlocked(tokenB)) }
                assertTrue(service.captureOnDemandShot(timeoutMs = 500L) is CaptureShotResult.SecureBlocked)
                assertTrue(service.isLastCaptureSecure())
                releaseProvider.countDown()
                reader.join(2_000L)
                assertFalse(reader.isAlive)
                assertFalse("旧快照读取者应返回 false", staleResult.get())
                assertTrue("旧快照清理不得覆盖并发新登记的安全态", service.isLastCaptureSecure())
            } finally {
                releaseProvider.countDown()
                reader.join(2_000L)
            }
        } finally {
            service.onDemandShotHook = null
            service.observedWindowsHook = null
            service.stopSharing()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
