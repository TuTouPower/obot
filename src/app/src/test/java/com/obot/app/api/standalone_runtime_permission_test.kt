package com.obot.app.api

import android.Manifest
import com.obot.app.agent.InMemorySecretStore
import com.obot.app.agent.LocalAgentStore
import com.obot.app.ui.PermissionRequestActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** t0180 生产运行时拉起分发：未知/已授/未授三态经真实 StandaloneOpenApiRuntime 执行。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StandaloneRuntimePermissionTest {
    private fun runtime(): StandaloneOpenApiRuntime {
        val app = RuntimeEnvironment.getApplication()
        return StandaloneOpenApiRuntime(app, LocalAgentStore(app, InMemorySecretStore()))
    }

    @Test
    fun `unknown permission id is rejected without launching`() {
        val app = RuntimeEnvironment.getApplication()
        val outcome = runtime().requestOptionalPermission("nope")
        assertEquals(ApiPermissionRequestOutcome.UnknownPermission, outcome)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun `already granted permission returns without launching`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        val outcome = runtime().requestOptionalPermission("media_images")
        assertEquals(ApiPermissionRequestOutcome.AlreadyGranted, outcome)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun `files_all status follows external storage manager state not runtime permission`() {
        try {
            com.obot.app.agent.StandaloneAgentHost.externalStorageManagerChecker = { true }
            val grantedJson = runtime().permissionStatusJson()
            val grantedEntry = (0 until grantedJson.getJSONArray("permissions").length())
                .map { grantedJson.getJSONArray("permissions").getJSONObject(it) }
                .first { it.getString("id") == "files_all" }
            assertEquals(true, grantedEntry.getBoolean("granted"))

            val grantedOutcome = runtime().requestOptionalPermission("files_all")
            assertEquals(ApiPermissionRequestOutcome.AlreadyGranted, grantedOutcome)
        } finally {
            com.obot.app.agent.StandaloneAgentHost.externalStorageManagerChecker =
                { runCatching { android.os.Environment.isExternalStorageManager() }.getOrDefault(false) }
        }
    }

    @Test
    fun `contacts and sms status reflect runtime grants and permission lists`() {
        val app = RuntimeEnvironment.getApplication()
        com.obot.app.agent.StandaloneAgentHost.externalStorageManagerChecker = { false }

        fun entry(id: String): org.json.JSONObject {
            val json = runtime().permissionStatusJson()
            val arr = json.getJSONArray("permissions")
            return (0 until arr.length()).map { arr.getJSONObject(it) }.first { it.getString("id") == id }
        }

        val deniedContacts = entry("contacts_read")
        assertEquals(false, deniedContacts.getBoolean("granted"))
        assertEquals(
            Manifest.permission.READ_CONTACTS,
            deniedContacts.getJSONArray("permissions").getString(0),
        )
        assertEquals(false, entry("sms_read").getBoolean("granted"))

        shadowOf(app).grantPermissions(
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.READ_SMS,
        )
        val grantedContacts = entry("contacts_read")
        assertEquals(true, grantedContacts.getBoolean("granted"))
        assertEquals(
            Manifest.permission.READ_CONTACTS,
            grantedContacts.getJSONArray("permissions").getString(0),
        )
        val grantedSms = entry("sms_read")
        assertEquals(true, grantedSms.getBoolean("granted"))
        assertEquals(
            Manifest.permission.READ_SMS,
            grantedSms.getJSONArray("permissions").getString(0),
        )
    }

    @Test
    fun `camera location call and notification status reflect runtime grants`() {
        val app = RuntimeEnvironment.getApplication()

        fun entry(id: String): org.json.JSONObject {
            val json = runtime().permissionStatusJson()
            val arr = json.getJSONArray("permissions")
            return (0 until arr.length()).map { arr.getJSONObject(it) }.first { it.getString("id") == id }
        }

        assertEquals(false, entry("camera_capture").getBoolean("granted"))
        assertEquals(
            Manifest.permission.CAMERA,
            entry("camera_capture").getJSONArray("permissions").getString(0),
        )
        assertEquals(false, entry("location_fine").getBoolean("granted"))
        assertEquals(
            Manifest.permission.ACCESS_FINE_LOCATION,
            entry("location_fine").getJSONArray("permissions").getString(0),
        )
        assertEquals(false, entry("location_coarse").getBoolean("granted"))
        assertEquals(false, entry("call_phone").getBoolean("granted"))
        assertEquals(
            Manifest.permission.CALL_PHONE,
            entry("call_phone").getJSONArray("permissions").getString(0),
        )
        val notification = entry("notification_listener")
        assertEquals(false, notification.getBoolean("granted"))
        assertEquals(
            Manifest.permission.BIND_NOTIFICATION_LISTENER_SERVICE,
            notification.getJSONArray("permissions").getString(0),
        )

        shadowOf(app).grantPermissions(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.CALL_PHONE,
        )
        assertEquals(true, entry("camera_capture").getBoolean("granted"))
        assertEquals(true, entry("location_fine").getBoolean("granted"))
        assertEquals(true, entry("location_coarse").getBoolean("granted"))
        assertEquals(true, entry("call_phone").getBoolean("granted"))
        // 通知使用权不经运行时授予保持未开。
        assertEquals(false, entry("notification_listener").getBoolean("granted"))
    }

    @Test
    fun `peripheral and device endpoints expose board id from snapshot and bonded fallback`() {
        val app = RuntimeEnvironment.getApplication()
        try {
            com.obot.app.agent.StandaloneAgentHost.installTestPeripheralSnapshot(
                com.obot.app.agent.PeripheralStatusSnapshot(
                    connected = true,
                    boardId = "obot-8uNeAugj",
                    linkSummary = "USB 有线直连",
                ),
            )
            assertEquals("obot-8uNeAugj", runtime().peripheralJson().getString("board_id"))
            assertEquals("obot-8uNeAugj", runtime().deviceJson().getString("board_id"))

            // 已绑未连：快照无板号时回退已绑候选广播名（冷启同源），经生产同步路径置上下文。
            com.obot.app.agent.StandaloneAgentHost.installTestPeripheralSnapshot(
                com.obot.app.agent.PeripheralStatusSnapshot(connected = false),
            )
            shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
            val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
            val bonded = adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF")
            shadowOf(bonded).setName("obot-CcNADXFr")
            shadowOf(adapter).setBondedDevices(setOf(bonded))
            val store = com.obot.app.agent.LocalAgentStore(app, com.obot.app.agent.InMemorySecretStore())
            store.saveConfig(
                com.obot.app.agent.testAgentConfig().copy(apiEnabled = true, apiPort = 18765),
            )
            val previousProbe = OpenApiServiceHost.accessibilityBoundProbe
            OpenApiServiceHost.accessibilityBoundProbe = { true }
            try {
                OpenApiServiceHost.sync(app, store)
                assertEquals("obot-CcNADXFr", runtime().peripheralJson().getString("board_id"))
                assertEquals("obot-CcNADXFr", runtime().deviceJson().getString("board_id"))
            } finally {
                OpenApiServiceHost.stop()
                OpenApiServiceHost.accessibilityBoundProbe = previousProbe
            }
        } finally {
            com.obot.app.agent.StandaloneAgentHost.resetForTest()
        }
    }

    @Test
    fun `discovery identity prefers retained snapshot board over first bonded candidate`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
        val devA = adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF")
        shadowOf(devA).setName("obot-00AAAA11")
        val devB = adapter.getRemoteDevice("11:22:33:44:55:66")
        shadowOf(devB).setName("obot-00BBBB22")
        shadowOf(adapter).setBondedDevices(setOf(devA, devB))
        com.obot.app.agent.StandaloneAgentHost.installTestPeripheralSnapshot(
            com.obot.app.agent.PeripheralStatusSnapshot(
                connected = false,
                boardId = "obot-00BBBB22",
                deviceAddress = "11:22:33:44:55:66",
            ),
        )
        val store = com.obot.app.agent.LocalAgentStore(app, com.obot.app.agent.InMemorySecretStore())
        store.saveConfig(
            com.obot.app.agent.testAgentConfig().copy(apiEnabled = true, apiPort = 18765),
        )
        val previousProbe = OpenApiServiceHost.accessibilityBoundProbe
        OpenApiServiceHost.accessibilityBoundProbe = { true }
        try {
            OpenApiServiceHost.sync(app, store)
            assertEquals(
                "obot-00BBBB22",
                OpenApiServiceHost.discoveryIdentity(store)?.peripheral,
            )
        } finally {
            OpenApiServiceHost.stop()
            OpenApiServiceHost.accessibilityBoundProbe = previousProbe
            com.obot.app.agent.StandaloneAgentHost.resetForTest()
        }
    }

    @Test
    fun `notifications list without listener access is missing`() {
        val outcome = runtime().notificationsList(null, null, 10)
        assertEquals(ApiNotificationsResult.Missing("notification_listener"), outcome)
    }

    @Test
    fun `connected notification listener yields ready list and granted status`() {
        val controller = org.robolectric.Robolectric.buildService(
            com.obot.app.service.ObotNotificationListenerService::class.java,
        ).create()
        try {
            controller.get().onListenerConnected()
            com.obot.app.service.ObotNotificationCache.add(
                com.obot.app.service.ObotNotificationRecord(
                    id = 42,
                    packageName = "com.example.app",
                    title = "测试标题",
                    text = "测试正文",
                    postedAtMs = 1796910000000L,
                ),
            )
            val ready = runtime().notificationsList(null, null, 10)
            assertTrue(ready is ApiNotificationsResult.Ready)
            val json = (ready as ApiNotificationsResult.Ready).json
            assertEquals(true, json.getBoolean("permission_granted"))
            assertTrue(json.isNull("guidance"))
            val record = json.getJSONArray("notifications").getJSONObject(0)
            assertEquals(42, record.getInt("id"))
            assertEquals("com.example.app", record.getString("package"))
            assertEquals("测试标题", record.getString("title"))
            assertEquals("测试正文", record.getString("text"))
            assertEquals(1796910000000L, record.getLong("posted_at_ms"))

            val status = runtime().permissionStatusJson()
            val arr = status.getJSONArray("permissions")
            val entry = (0 until arr.length()).map { arr.getJSONObject(it) }
                .first { it.getString("id") == "notification_listener" }
            assertEquals(true, entry.getBoolean("granted"))
        } finally {
            com.obot.app.service.ObotNotificationCache.clear()
            controller.get().onListenerDisconnected()
            controller.destroy()
        }
    }

    @Test
    fun `ungranted runtime permission launches transparent request activity`() {
        val app = RuntimeEnvironment.getApplication()
        val outcome = runtime().requestOptionalPermission("media_images")
        assertEquals(ApiPermissionRequestOutcome.Launched, outcome)
        val intent = shadowOf(app).nextStartedActivity
        assertEquals(PermissionRequestActivity::class.java.name, intent?.component?.className)
    }
    @Test
    fun `phone mic permission block follows routing and grant state`() {
        val app = RuntimeEnvironment.getApplication()
        val store = LocalAgentStore(app, InMemorySecretStore())
        val runtime = StandaloneOpenApiRuntime(app, store)
        val host = com.obot.app.agent.StandaloneAgentHost
        val savedChecker = host.recordPermissionChecker
        host.lastAppContext = app
        try {
            host.recordPermissionChecker = { false }
            // 未连接 + AUTO：走手机麦 → 阻断。
            host.installTestPeripheralSnapshot(com.obot.app.agent.PeripheralStatusSnapshot(connected = false))
            assertEquals("microphone_record", runtime.phoneMicPermissionBlock()?.id)
            // 已授权 → 放行。
            host.recordPermissionChecker = { true }
            assertNull(runtime.phoneMicPermissionBlock())
            // 板载麦就绪 + AUTO → 豁免（不走手机麦）。
            host.recordPermissionChecker = { false }
            host.installTestPeripheralSnapshot(
                com.obot.app.agent.PeripheralStatusSnapshot(
                    connected = true,
                    micState = com.obot.app.bridge.HidMicState.READY,
                ),
            )
            assertNull(runtime.phoneMicPermissionBlock())
            // 强制外设麦 → 豁免；强制手机麦 → 阻断。
            store.saveConfig(
                store.loadConfig().copy(voiceSourceMode = com.obot.app.agent.VoiceSourceMode.PERIPHERAL),
            )
            host.installTestPeripheralSnapshot(
                com.obot.app.agent.PeripheralStatusSnapshot(
                    connected = true,
                    micState = com.obot.app.bridge.HidMicState.ABSENT,
                ),
            )
            assertNull(runtime.phoneMicPermissionBlock())
            store.saveConfig(
                store.loadConfig().copy(voiceSourceMode = com.obot.app.agent.VoiceSourceMode.PHONE),
            )
            assertEquals("microphone_record", runtime.phoneMicPermissionBlock()?.id)
        } finally {
            host.recordPermissionChecker = savedChecker
            host.installTestPeripheralSnapshot(com.obot.app.agent.PeripheralStatusSnapshot())
        }
    }

    @Test
    fun `minimal mode runtime voice listen fails explicitly instead of fabricating timeout`() {
        val app = RuntimeEnvironment.getApplication()
        val store = LocalAgentStore(app, InMemorySecretStore())
        store.saveConfig(com.obot.app.agent.testAgentConfig(minimalMode = true))
        val runtime = StandaloneOpenApiRuntime(app, store)
        assertEquals(ApiVoiceListenResult.StartFailed, runtime.listenForTranscript(1_000))
    }

    @Test
    fun `minimal mode hides microphone permission and rejects its request as unsupported without launching`() {
        val app = RuntimeEnvironment.getApplication()
        val store = LocalAgentStore(app, InMemorySecretStore())
        store.saveConfig(com.obot.app.agent.testAgentConfig(minimalMode = true))
        val minimalRuntime = StandaloneOpenApiRuntime(app, store)

        fun statusIds(runtime: StandaloneOpenApiRuntime): List<String> {
            val arr = runtime.permissionStatusJson().getJSONArray("permissions")
            return (0 until arr.length()).map { arr.getJSONObject(it).getString("id") }
        }
        assertFalse(statusIds(minimalRuntime).contains("microphone_record"))
        assertEquals(11, statusIds(minimalRuntime).size)
        assertEquals(
            ApiPermissionRequestOutcome.UnsupportedInMinimalMode,
            minimalRuntime.requestOptionalPermission("microphone_record"),
        )
        assertNull(shadowOf(app).nextStartedActivity)
        // 其他极简权限请求不受影响。
        assertEquals(ApiPermissionRequestOutcome.Launched, minimalRuntime.requestOptionalPermission("media_images"))
        shadowOf(app).nextStartedActivity

        store.saveConfig(store.loadConfig().copy(minimalMode = false))
        val fullRuntime = StandaloneOpenApiRuntime(app, store)
        assertTrue(statusIds(fullRuntime).contains("microphone_record"))
        assertEquals(ApiPermissionRequestOutcome.Launched, fullRuntime.requestOptionalPermission("microphone_record"))
        assertEquals(PermissionRequestActivity::class.java.name, shadowOf(app).nextStartedActivity?.component?.className)
    }
}
