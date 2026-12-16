package com.obot.app.ui

import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.obot.app.R
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.InMemorySecretStore
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.SecretStore
import com.obot.app.agent.PeripheralStatusSnapshot
import com.obot.app.api.ApiAuditLog
import com.obot.app.api.DiscoverableServiceRegistry
import com.obot.app.api.DiscoveryController
import com.obot.app.api.LanDiscoveryPublisher
import com.obot.app.api.LanDiscoveryTxt
import com.obot.app.api.OpenApiEndpoints
import com.obot.app.api.OpenApiServiceHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class OpenApiSettingsUiTest {
    @After
    fun reset() {
        AgentSettingsActivity.secretStoreFactory = null
        OpenApiServiceHost.resetForTest()
    }

    private fun app() = RuntimeEnvironment.getApplication()

    @Test
    fun `computer control defaults off and risk guard defaults on in the sheet`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { activityController ->
            val activity = activityController.get()
            val store = LocalAgentStore(app(), secrets)
            val defaults = store.loadConfig()
            assertFalse(defaults.apiEnabled)
            assertTrue(defaults.riskGuardEnabled)
            activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)
            assertFalse(activity.findViewById<Switch>(R.id.swComputerControl).isChecked)
            assertTrue(activity.findViewById<Switch>(R.id.swRiskGuard).isChecked)
            assertTrue(activity.findViewById<TextView>(R.id.tvComputerControlEndpoint).text.contains("未开启"))
            // Token 生成/复制/轮换入口已从主设置流移除（界面不再出现 Token 文案输入或按钮）。
            assertFalse(viewTexts(activity.findViewById(R.id.panelComputerControl)).any { it.contains("Token") })
            assertTrue(activity.findViewById<TextView>(R.id.tvComputerControlReadiness).text.contains("未开启"))
        }
    }

    @Test
    fun `enabling computer control persists without generating a token and keeps the port editable`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { activityController ->
            val activity = activityController.get()
            val store = LocalAgentStore(app(), secrets)
            activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)
            activity.findViewById<Switch>(R.id.swComputerControl).performClick()
            await { store.loadConfig().apiEnabled }
            val saved = store.loadConfig()
            assertEquals(com.obot.app.ui.ThemeMode.SYSTEM, saved.themeMode)
            assertTrue(
                activity.findViewById<TextView>(R.id.tvComputerControlEndpoint).text.contains("已开启") ||
                    activity.findViewById<TextView>(R.id.tvComputerControlEndpoint).text.contains("监听"),
            )

            val port = activity.findViewById<EditText>(R.id.etApiPort)
            port.setText("18765")
            activity.findViewById<Button>(R.id.btnSaveApiPort).performClick()
            await { store.loadConfig().apiPort == 18765 }
            assertEquals(com.obot.app.executor.BlePointerPolicy.AUTO, store.loadConfig().pointerPolicy)
        }
    }

    @Test
    fun `device name saves immediately and persists with small device id`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { activityController ->
            val activity = activityController.get()
            val store = LocalAgentStore(app(), secrets)
            activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)
            activity.findViewById<EditText>(R.id.etDeviceName).setText("#01号机")
            activity.findViewById<Button>(R.id.btnSaveDeviceIdentity).performClick()
            await { store.loadConfig().deviceName == "#01号机" }
            assertEquals(
                "device_id: ${store.loadConfig().deviceId}",
                activity.findViewById<TextView>(R.id.tvDeviceIdSmall).text.toString(),
            )
            assertTrue(
                activity.findViewById<TextView>(R.id.tvComputerControlStatus).text.contains("广播已刷新") ||
                    activity.findViewById<TextView>(R.id.tvComputerControlStatus).text.contains("已保存"),
            )

            activity.findViewById<EditText>(R.id.etDeviceName).setText("   ")
            activity.findViewById<Button>(R.id.btnSaveDeviceIdentity).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("#01号机", store.loadConfig().deviceName)
            assertTrue(
                activity.findViewById<TextView>(R.id.tvComputerControlStatus).text.contains("不能为空"),
            )
        }
    }

    @Test
    fun `candidate fallback surfaces a real scan failure when bluetooth is unavailable`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        shadowOf(app()).grantPermissions(
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.BLUETOOTH_SCAN,
        )
        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { activityController ->
            val activity = activityController.get()
            activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)
            activity.offerBoardCandidates()
            shadowOf(Looper.getMainLooper()).idle()
            val status = activity.findViewById<TextView>(R.id.tvComputerControlStatus).text.toString()
            // 扫描失败时必须如实回显真实原因，不能伪装成「未发现设备」的空列表。
            assertTrue(
                "扫描失败应精确提示蓝牙不可用，实际为：$status",
                status.startsWith("手机蓝牙未开启："),
            )
            assertFalse(
                "不得停留在扫描中的初始提示（回调丢失时这里会命中）：$status",
                status.contains("正在扫描"),
            )
        }
    }

    @Test
    fun `minimal mode switch persists even without vlm config`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { activityController ->
            val activity = activityController.get()
            val store = LocalAgentStore(app(), secrets)
            activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)
            val minimalSwitch = activity.findViewById<Switch>(R.id.swMinimalMode)
            assertTrue(minimalSwitch.isChecked)
            minimalSwitch.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(store.loadConfig().minimalMode)
            minimalSwitch.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(store.loadConfig().minimalMode)
        }
    }

    @Test
    fun `switching minimal mode on in settings cancels in-flight voice capture`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        val store = LocalAgentStore(app(), secrets)
        store.saveConfig(
            AgentConfig(minimalMode = false).copy(
                voiceSourceMode = com.obot.app.agent.VoiceSourceMode.PHONE,
            ),
        )
        val started = java.util.concurrent.CountDownLatch(1)
        val stopped = java.util.concurrent.CountDownLatch(1)
        com.obot.app.agent.StandaloneAgentHost.phoneMicCaptureProvider = { _ ->
            object : com.obot.app.voice.PhoneMicCapture {
                override fun capture(
                    stop: com.obot.app.agent.HardStopController,
                ): com.obot.app.voice.PhoneMicResult {
                    started.countDown()
                    stop.register { stopped.countDown() }
                    stopped.await(2, TimeUnit.SECONDS)
                    return com.obot.app.voice.PhoneMicResult.Failure("已停止")
                }
            }
        }
        com.obot.app.agent.StandaloneAgentHost.recordPermissionChecker = { true }
        com.obot.app.agent.StandaloneAgentHost.installTestPeripheralSnapshot(
            PeripheralStatusSnapshot(
                connected = true,
                micState = com.obot.app.bridge.HidMicState.ABSENT,
            ),
        )
        try {
            assertTrue(
                com.obot.app.agent.StandaloneAgentHost.triggerManualVoiceListen(app(), store),
            )
            assertTrue("全功能模式下手机麦采集应已启动", started.await(2, TimeUnit.SECONDS))

            Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { activityController ->
                val activity = activityController.get()
                activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)
                val minimalSwitch = activity.findViewById<Switch>(R.id.swMinimalMode)
                assertFalse(minimalSwitch.isChecked)
                minimalSwitch.performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(store.loadConfig().minimalMode)
                assertTrue(
                    "设置页切入极简模式必须立即终止在途收音",
                    stopped.await(1, TimeUnit.SECONDS),
                )
            }
        } finally {
            com.obot.app.agent.StandaloneAgentHost.resetForTest()
        }
    }

    @Test
    fun `toggling minimal mode persists and refreshes mdns txt with minimal_mode immediately`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        val store = LocalAgentStore(app(), secrets)
        store.saveConfig(
            AgentConfig(
                apiEnabled = true,
                apiPort = 8765,
                deviceId = "id-1",
                deviceName = "#01号机",
                minimalMode = true,
            ),
        )
        val registrations = mutableListOf<Map<String, String>>()
        val registry = object : DiscoverableServiceRegistry {
            override fun register(instanceName: String, serviceType: String, port: Int, txt: Map<String, String>) {
                registrations += txt
            }
            override fun unregister() = Unit
        }
        val controller = DiscoveryController(
            publisherFactory = { LanDiscoveryPublisher(registry) },
            identityProvider = { OpenApiServiceHost.discoveryIdentity(it) },
            peripheralStates = MutableStateFlow(PeripheralStatusSnapshot()),
            scopeFactory = { CoroutineScope(SupervisorJob() + Dispatchers.Unconfined) },
        )
        OpenApiServiceHost.discovery = controller
        controller.start(app(), store)
        assertEquals("true", registrations.last()[LanDiscoveryTxt.KEY_MINIMAL_MODE])

        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { activityController ->
            val activity = activityController.get()
            activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)
            val minimalSwitch = activity.findViewById<Switch>(R.id.swMinimalMode)
            assertTrue(minimalSwitch.isChecked)
            minimalSwitch.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(store.loadConfig().minimalMode)
            assertEquals("false", registrations.last()[LanDiscoveryTxt.KEY_MINIMAL_MODE])

            minimalSwitch.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(store.loadConfig().minimalMode)
            assertEquals("true", registrations.last()[LanDiscoveryTxt.KEY_MINIMAL_MODE])
        }
    }

    @Test
    fun `risk guard requires explicit confirmation before disabling and can be re-enabled`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { activityController ->
            val activity = activityController.get()
            val store = LocalAgentStore(app(), secrets)
            activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)
            val riskSwitch = activity.findViewById<Switch>(R.id.swRiskGuard)
            riskSwitch.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val cancelDialog = ShadowDialog.getLatestDialog() as AlertDialog
            cancelDialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(store.loadConfig().riskGuardEnabled)
            assertTrue(riskSwitch.isChecked)

            riskSwitch.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val confirmDialog = ShadowDialog.getLatestDialog() as AlertDialog
            confirmDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            await { !store.loadConfig().riskGuardEnabled }
            assertFalse(riskSwitch.isChecked)
            assertTrue(activity.findViewById<TextView>(R.id.tvRiskGuardHint).text.contains("最小安全底线"))

            riskSwitch.performClick()
            await { store.loadConfig().riskGuardEnabled }
            assertTrue(riskSwitch.isChecked)
        }
    }

    @Test
    fun `local risk guard change is written to the audit log with old and new values`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { activityController ->
            val activity = activityController.get()
            activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)
            activity.applyRiskGuardToggle(false)
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val audit = File(app().filesDir, ApiAuditLog.DIRECTORY + "/" + ApiAuditLog.FILE_NAME)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline &&
                (!audit.isFile || !audit.readText(Charsets.UTF_8).contains("local-ui"))
            ) {
                Thread.sleep(10)
            }
            assertTrue(audit.isFile)
            val text = audit.readText(Charsets.UTF_8)
            assertTrue(text.contains("risk_guard_enabled"))
            assertTrue(text.contains("\"old\":\"true\""))
            assertTrue(text.contains("\"new\":\"false\""))
            assertTrue(text.contains("local-ui"))
        }
    }

    @Test
    fun `invalid port is rejected without changing persisted configuration`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { activityController ->
            val activity = activityController.get()
            val store = LocalAgentStore(app(), secrets)
            activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)
            val port = activity.findViewById<EditText>(R.id.etApiPort)
            port.setText("80")
            activity.findViewById<Button>(R.id.btnSaveApiPort).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(AgentConfig.DEFAULT_API_PORT, store.loadConfig().apiPort)
            assertTrue(activity.findViewById<TextView>(R.id.tvComputerControlStatus).text.contains("1024..65535"))
        }
    }

    @Test
    fun `saving the port keeps its operation feedback while the sheet re-renders`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { activityController ->
            val activity = activityController.get()
            val store = LocalAgentStore(app(), secrets)
            activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)
            activity.findViewById<TextView>(R.id.tvRiskGuardState).text.let { state ->
                assertTrue("风险拦截状态应在独立提示栏展示", state.contains("风险拦截"))
            }

            activity.findViewById<EditText>(R.id.etApiPort).setText("18765")
            activity.findViewById<Button>(R.id.btnSaveApiPort).performClick()
            await { store.loadConfig().apiPort == 18765 }

            val status = activity.findViewById<TextView>(R.id.tvComputerControlStatus).text.toString()
            assertTrue("端口保存反馈不得被重绘覆盖，实际为：$status", status.contains("端口已保存"))
            assertTrue(activity.findViewById<TextView>(R.id.tvRiskGuardState).text.contains("风险拦截"))
        }
    }

    @Test
    fun `computer control and risk flags round trip through encrypted snapshot and backup`() {
        val secrets = InMemorySecretStore()
        val store = LocalAgentStore(app(), secrets)
        // 先物化身份，确保往返断言比较的是非空 device_id/device_name。
        val base = store.deviceConfig()
        assertTrue(base.deviceId.isNotBlank())
        assertTrue(base.deviceName.isNotBlank())
        val config = base.copy(
            apiEnabled = true,
            apiPort = 19000,
            pointerPolicy = com.obot.app.executor.BlePointerPolicy.FORCE_ABS,
            themeMode = com.obot.app.ui.ThemeMode.LIGHT,
            riskGuardEnabled = false,
        )
        store.saveConfig(config)
        val passphrase = "open api backup passphrase".toCharArray()
        val backup = store.exportBackup(passphrase)
        val restoredStore = LocalAgentStore(app(), InMemorySecretStore())
        restoredStore.restoreBackup(backup, passphrase)
        val restored = restoredStore.loadConfig()
        assertEquals(19000, restored.apiPort)
        assertEquals(config.pointerPolicy, restored.pointerPolicy)
        assertEquals(config.themeMode, restored.themeMode)
        assertFalse(restored.riskGuardEnabled)
        assertEquals(base.deviceId, restored.deviceId)
        assertEquals(base.deviceName, restored.deviceName)
    }

    @Test
    fun `computer control readiness shows ready with empty token zero vlm and connected peripheral`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        OpenApiServiceHost.secretStoreFactory = { secrets }
        val store = LocalAgentStore(app(), secrets)
        store.saveConfig(
            store.deviceConfig().copy(apiEnabled = true, vlmProfiles = emptyList()),
        )
        val client = com.obot.app.bridge.BleHidClient(object : com.obot.app.bridge.HidTransport {
            override fun write(line: String): String =
                if (line.startsWith("hello")) "ok hello" else "${line.substringBefore(' ')} ok"
            override fun state(): com.obot.app.bridge.LinkState = com.obot.app.bridge.LinkState.CONNECTED
            override fun close() = Unit
        }).apply { connect() }
        com.obot.app.agent.StandaloneAgentHost.installTestPeripheral(
            client = client,
            snapshot = com.obot.app.agent.PeripheralStatusSnapshot(
                connected = true,
                hidReady = true,
                mode = com.obot.app.bridge.HidMode.USB_ABS,
                linkSummary = "外设已连接",
            ),
        )
        try {
            Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { activityController ->
                val activity = activityController.get()
                activity.accessibilityBoundProvider = { true }
                activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)
                val text = activity.findViewById<TextView>(R.id.tvComputerControlReadiness).text.toString()
                // 前缀「电脑控制就绪判定：」三个分支都有，必须断言就绪分支自身的文案段。
                assertTrue(
                    "空口令/零 VLM 且无障碍+外设就位时应显示就绪分支，实际为：$text",
                    text.contains("：就绪（无障碍与外设均在位"),
                )
                assertFalse("就绪分支不得同时给出待处理原因，实际为：$text", text.contains("待处理"))
            }
        } finally {
            com.obot.app.agent.StandaloneAgentHost.resetForTest()
        }
    }

    @Test
    fun `computer control readiness shows pending when peripheral is disconnected`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        OpenApiServiceHost.secretStoreFactory = { secrets }
        val store = LocalAgentStore(app(), secrets)
        store.saveConfig(
            store.deviceConfig().copy(apiEnabled = true, vlmProfiles = emptyList()),
        )
        com.obot.app.agent.StandaloneAgentHost.resetForTest()
        try {
            Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { activityController ->
                val activity = activityController.get()
                activity.accessibilityBoundProvider = { true }
                activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)
                val text = activity.findViewById<TextView>(R.id.tvComputerControlReadiness).text.toString()
                assertEquals("外设未连接时必须落到待处理分支，实际为：$text", "电脑控制就绪判定：待处理 · 外设未连接", text)
            }
        } finally {
            com.obot.app.agent.StandaloneAgentHost.resetForTest()
        }
    }

    private class FailingWriteSecretStore : SecretStore {
        private val delegate = InMemorySecretStore()
        var failWrites = false
        override fun read(key: String): String? = delegate.read(key)
        override fun write(key: String, value: String) {
            if (failWrites) throw IllegalStateException("simulated write failure")
            delegate.write(key, value)
        }
    }

    @Test
    fun `risk guard save failure surfaces an error and rolls the switch back`() {
        val secrets = FailingWriteSecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        val store = LocalAgentStore(app(), secrets)
        store.saveConfig(store.loadConfig().copy(riskGuardEnabled = false))

        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { activityController ->
            val activity = activityController.get()
            val storeInActivity = LocalAgentStore(app(), secrets)
            activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)
            val riskSwitch = activity.findViewById<Switch>(R.id.swRiskGuard)
            val status = activity.findViewById<TextView>(R.id.tvComputerControlStatus)
            assertFalse(riskSwitch.isChecked)

            // 开启分支保存失败：提示错误、开关回滚到已保存值、持久化不变。
            secrets.failWrites = true
            riskSwitch.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("保存风险拦截开关失败，请重试。", status.text.toString())
            assertFalse(riskSwitch.isChecked)
            assertFalse(storeInActivity.loadConfig().riskGuardEnabled)

            // 先成功开启，再走关闭确认分支的保存失败：同样提示并回滚为开启。
            secrets.failWrites = false
            riskSwitch.performClick()
            await { storeInActivity.loadConfig().riskGuardEnabled }
            assertTrue(riskSwitch.isChecked)

            secrets.failWrites = true
            riskSwitch.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("保存风险拦截开关失败，请重试。", status.text.toString())
            assertTrue(riskSwitch.isChecked)
            assertTrue(storeInActivity.loadConfig().riskGuardEnabled)
        }
    }

    @Test
    fun `endpoint sheet shows the real address and switches stay independent`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { activityController ->
            val activity = activityController.get()
            val store = LocalAgentStore(app(), secrets)
            activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)

            activity.findViewById<Switch>(R.id.swComputerControl).performClick()
            await { store.loadConfig().apiEnabled }
            val port = store.loadConfig().apiPort
            val endpoint = activity.findViewById<TextView>(R.id.tvComputerControlEndpoint)
            assertTrue(
                "端点展示应含按当前端口派生的实际地址 ${OpenApiEndpoints.display(port)}，实际为：${endpoint.text}",
                endpoint.text.contains(OpenApiEndpoints.display(port)),
            )
            assertTrue(endpoint.text.contains(":$port"))

            // 关闭风险拦截不联动关闭电脑控制。
            val riskSwitch = activity.findViewById<Switch>(R.id.swRiskGuard)
            riskSwitch.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            await { !store.loadConfig().riskGuardEnabled }
            assertTrue(store.loadConfig().apiEnabled)
            assertTrue(endpoint.text.contains(OpenApiEndpoints.display(port)))

            // 关闭电脑控制不联动改动风险开关状态。
            activity.findViewById<Switch>(R.id.swComputerControl).performClick()
            await { !store.loadConfig().apiEnabled }
            assertFalse(store.loadConfig().riskGuardEnabled)
            assertFalse(riskSwitch.isChecked)
        }
    }

    @Test
    fun `computer control sheet refreshes displayed lan url automatically when network changes`() {
        var activeIp = "192.168.31.16"
        OpenApiEndpoints.networkInterfacesProvider = { listOf("wlan0" to listOf(activeIp)) }
        val freePort = java.net.ServerSocket(0).use { it.localPort }
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        OpenApiServiceHost.secretStoreFactory = { secrets }
        val store = LocalAgentStore(app(), secrets)
        store.saveConfig(store.deviceConfig().copy(apiPort = freePort))
        OpenApiServiceHost.accessibilityBoundProbe = { true }

        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { activityController ->
            val activity = activityController.get()
            activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)
            activity.findViewById<Switch>(R.id.swComputerControl).performClick()
            await { store.loadConfig().apiEnabled && OpenApiServiceHost.isRunning() }
            val endpoint = activity.findViewById<TextView>(R.id.tvComputerControlEndpoint)
            assertTrue(
                "初始监听态应显示 $activeIp，实际为：${endpoint.text}",
                endpoint.text.contains("监听中 · http://192.168.31.16:$freePort"),
            )

            // 1) 通过真实 ConnectivityManager 回调触发网络变化，抽屉内监听地址与总览行均自动刷新。
            val cm = app().getSystemService(android.net.ConnectivityManager::class.java)
            val callback = shadowOf(cm).networkCallbacks.last()
            activeIp = "192.168.31.99"
            callback.onLinkPropertiesChanged(
                org.robolectric.shadows.ShadowNetwork.newInstance(104),
                android.net.LinkProperties(),
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(
                "网络回调后抽屉应自动刷新为 $activeIp，实际为：${endpoint.text}",
                endpoint.text.contains("监听中 · http://192.168.31.99:$freePort"),
            )

            // 2) 停留在设置总览页时，再次变更 IP 也同步刷新「电脑控制」摘要行。
            activity.closeSheet()
            shadowOf(Looper.getMainLooper()).idle()
            activeIp = "192.168.31.105"
            OpenApiServiceHost.notifyNetworkChangedForTest()
            shadowOf(Looper.getMainLooper()).idle()
            val summaryRow = activity.findViewById<android.view.View>(R.id.llGroupModel)
                .findViewWithTag<android.view.View>(SettingsUiBuilder.TAG_ROW_OPEN_API)
            assertTrue(
                "设置总览行应同步刷新为 $activeIp",
                viewTexts(summaryRow).any { it.contains("http://192.168.31.105:$freePort") },
            )
        }
    }

    @Test
    fun `computer control sheet shows inline accessibility recovery guide and button when unbound`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        OpenApiServiceHost.secretStoreFactory = { secrets }
        val store = LocalAgentStore(app(), secrets)
        val freePort = java.net.ServerSocket(0).use { it.localPort }
        store.saveConfig(store.deviceConfig().copy(apiEnabled = true, apiPort = freePort))

        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { activityController ->
            val activity = activityController.get()
            var bound = false
            activity.accessibilityBoundProvider = { bound }
            activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)
            shadowOf(Looper.getMainLooper()).idle()

            val guideBox = activity.findViewById<android.view.View>(R.id.llComputerControlA11yGuide)
            val guideText = activity.findViewById<TextView>(R.id.tvComputerControlA11yGuide)
            val fixBtn = activity.findViewById<Button>(R.id.btnComputerControlFixAccessibility)
            assertEquals(android.view.View.VISIBLE, guideBox.visibility)
            assertEquals(
                activity.getColor(R.color.status_error_bg),
                (guideBox.background as android.graphics.drawable.ColorDrawable).color,
            )
            assertTrue("抽屉告警应说明无障碍未运行：$guideText", guideText.text.toString().contains("暂停"))
            assertEquals("去授权", fixBtn.text.toString())

            // 无 WRITE_SECURE_SETTINGS 时点击直接跳系统无障碍设置，且携带高亮定位 Extra。
            fixBtn.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val launchedIntent = shadowOf(activity).nextStartedActivity
            assertEquals(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS, launchedIntent?.action)
            assertEquals(
                com.obot.app.service.AccessibilitySelfHeal.componentName(app()),
                launchedIntent?.getStringExtra(":settings:fragment_args_key"),
            )

            // 从未登记时即使持有 WRITE_SECURE_SETTINGS 也仍是首次授权：按钮保持「去授权」并跳系统设置，不静默写回。
            shadowOf(app()).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
            activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("去授权", fixBtn.text.toString())
            fixBtn.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS,
                shadowOf(activity).nextStartedActivity?.action,
            )
            assertFalse(
                com.obot.app.service.AccessibilitySelfHeal.isRegistered(
                    android.provider.Settings.Secure.getString(
                        app().contentResolver,
                        android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    ),
                    com.obot.app.service.AccessibilitySelfHeal.componentName(app()),
                ),
            )

            // 模拟系统重绑 ObotAccessibilityService.onServiceConnected()：抽屉原地更新至监听态并隐藏告警。
            activity.accessibilityBoundProvider = { com.obot.app.service.ObotAccessibilityService.state.value.connected }
            val svcCtrl = Robolectric.buildService(com.obot.app.service.ObotAccessibilityService::class.java).create()
            try {
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Void>(svcCtrl.get(), "onServiceConnected")
                await {
                    OpenApiServiceHost.isRunning() &&
                        activity.findViewById<TextView>(R.id.tvComputerControlEndpoint).text.toString().contains("监听中")
                }
                assertEquals(android.view.View.GONE, guideBox.visibility)
            } finally {
                svcCtrl.get().stopSharing()
                svcCtrl.destroy()
                OpenApiServiceHost.resetForTest()
                shadowOf(Looper.getMainLooper()).idle()
            }

            // 通过开关本身关闭电脑控制并切换为未绑定：校验落盘为 false，且抽屉呈非阻断提示色。
            activity.accessibilityBoundProvider = { bound }
            bound = false
            activity.findViewById<Switch>(R.id.swComputerControl).performClick()
            await { !LocalAgentStore(app(), secrets).loadConfig().apiEnabled }
            activity.openSheet(SettingsSheetKind.OPEN_API_SECURITY)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(android.view.View.VISIBLE, guideBox.visibility)
            assertEquals(
                activity.getColor(R.color.alert_bg),
                (guideBox.background as android.graphics.drawable.ColorDrawable).color,
            )
            assertTrue(guideText.text.toString().contains("无障碍看屏服务未绑定"))
        }
    }

    @Test
    fun `settings peripheral sheet removes hid token input and retired 3-minute pairing copy`() {
        val secrets = InMemorySecretStore()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        Robolectric.buildActivity(AgentSettingsActivity::class.java).setup().use { activityController ->
            val activity = activityController.get()
            activity.openSheet(SettingsSheetKind.ESP_CONN)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                "设置页不应再存在 etHidToken 视图资源",
                0,
                activity.resources.getIdentifier("etHidToken", "id", activity.packageName),
            )
            val sheet = activity.findViewById<android.view.View>(R.id.panelEspConn)
            val allTexts = viewTexts(sheet).joinToString("\n")
            assertFalse("设置页外设区不应再要求填写 HID Token: $allTexts", allTexts.contains("HID Token"))
            assertFalse("设置页外设区不应再出现外设鉴权口令入口: $allTexts", allTexts.contains("外设鉴权口令"))
            assertFalse("设置页外设区不应再提示已退役的 3 分钟超时: $allTexts", allTexts.contains("3 分钟"))
            assertTrue("应提示持续开放配对窗", allTexts.contains("持续开放配对窗"))
        }
    }

    private fun viewTexts(view: android.view.View): List<String> {
        val texts = mutableListOf<String>()
        if (view is TextView) texts += view.text.toString()
        if (view is android.widget.EditText) texts += view.hint?.toString().orEmpty()
        if (view is android.view.ViewGroup) {
            for (index in 0 until view.childCount) texts += viewTexts(view.getChildAt(index))
        }
        return texts
    }

    private fun await(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!predicate() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(predicate())
    }
}
