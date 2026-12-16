package com.obot.app.ui

import java.util.concurrent.TimeUnit
import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.app.NotificationManager
import android.provider.Settings
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.ImageView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.obot.app.R
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.InMemorySecretStore
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.PeripheralStatusSnapshot
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.agent.VlmProfile
import com.obot.app.agent.VlmTemplate
import com.obot.app.api.OpenApiEndpoints
import com.obot.app.api.OpenApiServiceHost
import com.obot.app.bridge.ControlTransport
import com.obot.app.bridge.HidMode
import com.obot.app.service.AccessibilitySnapshot
import com.google.android.material.switchmaterial.SwitchMaterial
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BridgeHomeUiTest {
    private val secrets = InMemorySecretStore()

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("local_agent", Context.MODE_PRIVATE).edit().clear().commit()
        BridgeHomeActivity.secretStoreFactory = { secrets }
        BridgeHomeActivity.accessibilitySnapshotProvider = {
            AccessibilitySnapshot(
                serviceBound = true,
                enabledServices = "com.obot.app/.service.ObotAccessibilityService",
                hasWriteSecureSettings = true,
                notificationsEnabled = true,
            )
        }
        StandaloneAgentHost.resetForTest()
    }

    @After
    fun tearDown() {
        BridgeHomeActivity.clearTestOverrides()
        StandaloneAgentHost.resetForTest()
        OpenApiServiceHost.resetForTest()
    }

    private fun app() = RuntimeEnvironment.getApplication()

    private fun store() = LocalAgentStore(app(), secrets)

    private fun launch(): AppCompatActivity {
        val controller = Robolectric.buildActivity(BridgeHomeActivity::class.java).setup()
        activities += controller.get()
        return controller.get()
    }

    private val activities = mutableListOf<AppCompatActivity>()

    @After
    fun finishActivities() {
        activities.forEach { activity -> runCatching { activity.finish() } }
        activities.clear()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun await(predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline) {
            idle()
            if (predicate()) return
            Thread.sleep(20)
        }
        assertTrue("等待条件超时", predicate())
    }

    private fun allViews(root: View): List<View> {
        val views = mutableListOf<View>()
        fun visit(view: View) {
            views += view
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index))
            }
        }
        visit(root)
        return views
    }

    @Test
    fun `camera denial and cancellation both return to a dismissible device sheet`() {
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        shadowOf(app()).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        val activity = launch()
        val shadow = shadowOf(activity)
        for (reason in listOf(QrScanActivity.REASON_NO_PERMISSION, null)) {
            activity.findViewById<Button>(R.id.btnBridgeScanBoard).performClick()
            val launch = shadow.nextStartedActivityForResult
            assertEquals(QrScanActivity::class.java.name, launch.intent.component?.className)
            assertTrue(launch.intent.getBooleanExtra(QrScanActivity.EXTRA_SHEET, false))
            shadow.receiveResult(
                launch.intent, android.app.Activity.RESULT_CANCELED,
                android.content.Intent().putExtra(QrScanActivity.EXTRA_REASON, reason),
            )
            idle()
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()
            assertTrue(dialog is com.google.android.material.bottomsheet.BottomSheetDialog && dialog.isShowing)
            dialog.cancel()
            idle()
            assertFalse(dialog.isShowing)
            assertTrue(activity.findViewById<Button>(R.id.btnBridgePickBoard).isShown)
        }
    }

    @Test
    fun `qr scan screen shows visible back button and title`() {
        val controller = org.robolectric.Robolectric.buildActivity(QrScanActivity::class.java).create()
        val qrActivity = controller.get()
        val views = allViews(qrActivity.window.decorView)
        assertTrue(views.filterIsInstance<TextView>().any { it.text?.toString() == "扫码连接" })
        val back = views.filterIsInstance<android.widget.ImageButton>()
            .firstOrNull { it.contentDescription?.toString() == "返回" }
        assertTrue("扫码页必须有可见返回按钮", back != null)
        assertTrue(back!!.performClick())
        idle()
        assertTrue(qrActivity.isFinishing)
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp")
    fun `large text keeps the bottom permission card reachable by scrolling`() {
        RuntimeEnvironment.setFontScale(1.6f)
        val activity = launch()
        idle()
        val scroll = allViews(activity.window.decorView).filterIsInstance<android.widget.ScrollView>().single()
        val permissions = activity.findViewById<View>(R.id.cardBridgePermissions)
        assertTrue(scroll.canScrollVertically(1))
        scroll.scrollTo(0, scroll.getChildAt(0).height)
        assertTrue(permissions.getGlobalVisibleRect(android.graphics.Rect()))
    }

    @Test
    fun `returning from permission settings refreshes the compact camera row`() {
        val controller = Robolectric.buildActivity(BridgeHomeActivity::class.java).setup()
        val activity = controller.get()
        fun cameraRowTexts() = allViews(
            activity.findViewById<View>(R.id.llBridgePermissions)
                .findViewWithTag<View>(PermissionCenterUi.TAG_ROW_PREFIX + "camera_capture"),
        ).filterIsInstance<TextView>().map { it.text.toString() }
        // 未授权紧凑行只显示「去授权」，不再并排「未授予」。
        assertEquals(listOf("相机拍照", "去授权"), cameraRowTexts())
        controller.pause()
        shadowOf(app()).grantPermissions(Manifest.permission.CAMERA)
        controller.resume()
        assertTrue(cameraRowTexts().contains("已授予"))
        controller.pause().stop().destroy()
    }

    @Test
    fun `minimal panel has no settings entry`() {
        val activity = launch()
        idle()
        val buttonTexts = allViews(activity.window.decorView)
            .filterIsInstance<Button>()
            .map { it.text.toString() }
        assertFalse("极简面板不得有设置入口：$buttonTexts", buttonTexts.any { it == "设置" })
        assertEquals(null, shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun `compact permission row has a single action with a chevron and no raw permission strings`() {
        val group = launch().findViewById<View>(R.id.llBridgePermissions)
        val row = group.findViewWithTag<View>(PermissionCenterUi.TAG_ROW_PREFIX + "camera_capture")
        val texts = allViews(row).filterIsInstance<TextView>()
        assertFalse(texts.any { it.text.contains("android.permission.") })
        val action = texts.single { it.text == "去授权" }
        assertTrue(action.compoundDrawablesRelative[2] != null)
        assertTrue(row.performClick())
    }

    @Test
    fun `ready BLE link shows no RSSI line and disconnect returns to pending state`() {
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        shadowOf(app()).grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
        )
        shadowOf(app().getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(app().packageName, true)
        shadowOf(app().getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        StandaloneAgentHost.installTestPeripheralSnapshot(
            PeripheralStatusSnapshot(
                connected = true, hidReady = true, transport = ControlTransport.BLE_GATT,
                deviceName = "obot-00003F2A", linkSummary = "RSSI -51 dBm",
            ),
        )
        val activity = launch()
        val dot = activity.findViewById<View>(R.id.vBridgeReadyDot)
        val warning = activity.findViewById<View>(R.id.cardBridgeAccessibilityBlocker)
        assertEquals(
            ContextCompat.getColor(app(), R.color.brand_primary),
            dot.backgroundTintList?.defaultColor,
        )
        assertEquals(View.GONE, warning.visibility)
        assertTrue(
            allViews(activity.window.decorView).filterIsInstance<TextView>()
                .none { it.text?.toString()?.contains("RSSI") == true },
        )
        assertEquals(
            ContextCompat.getColor(app(), R.color.amber_accent),
            activity.findViewById<Button>(R.id.btnBridgeDisconnect).currentTextColor,
        )
        assertTrue(activity.findViewById<Button>(R.id.btnBridgeDisconnect).performClick())
        idle()
        assertFalse(StandaloneAgentHost.peripheralState.value.connected)
        assertEquals(
            ContextCompat.getColor(app(), R.color.danger_accent),
            dot.backgroundTintList?.defaultColor,
        )
        assertEquals(View.GONE, warning.visibility)
        assertEquals(
            "未连接",
            activity.findViewById<TextView>(R.id.tvBridgePeripheralStatus).text.toString(),
        )
    }

    @Test
    fun `connected ble peripheral without transport still offers disconnect and shows no RSSI line`() {
        shadowOf(app()).grantPermissions(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
        )
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        val snapshot = PeripheralStatusSnapshot(
            connected = true,
            mode = HidMode.BLE_ABS,
            transport = ControlTransport.NONE,
            deviceName = "obot-l6cLxTXx",
            boardId = "obot-l6cLxTXx",
            linkSummary = "外设已连接（模式：ble_abs）",
        )
        StandaloneAgentHost.installTestPeripheralSnapshot(snapshot)
        val activity = launch()
        val status = activity.findViewById<TextView>(R.id.tvBridgePeripheralStatus)
        val disconnect = activity.findViewById<Button>(R.id.btnBridgeDisconnect)

        assertEquals(
            "蓝牙已连接 · obot-l6cLxTXx",
            status.text.toString(),
        )
        assertEquals(View.VISIBLE, disconnect.visibility)
        assertTrue(
            allViews(activity.window.decorView).filterIsInstance<TextView>()
                .none { it.text?.toString()?.contains("RSSI") == true },
        )

        StandaloneAgentHost.installTestPeripheralSnapshot(
            snapshot.copy(linkSummary = "RSSI -51 dBm"),
        )
        idle()
        assertTrue(
            allViews(activity.window.decorView).filterIsInstance<TextView>()
                .none { it.text?.toString()?.contains("RSSI") == true },
        )

        StandaloneAgentHost.installTestPeripheralSnapshot(snapshot)
        idle()

        assertTrue(disconnect.performClick())
        idle()
        assertFalse(
            "点击断开后状态仍连接：${StandaloneAgentHost.peripheralState.value}",
            StandaloneAgentHost.peripheralState.value.connected,
        )
        await { status.text.startsWith("未连接") }
        assertEquals(View.GONE, disconnect.visibility)
    }

    @Test
    fun `ble mode wins over stale usb transport for panel classification`() {
        StandaloneAgentHost.installTestPeripheralSnapshot(
            PeripheralStatusSnapshot(
                connected = true,
                mode = HidMode.BLE_ABS,
                transport = ControlTransport.USB_CDC,
                deviceName = "obot-l6cLxTXx",
                boardId = "obot-l6cLxTXx",
                linkSummary = "外设已连接（模式：ble_abs）",
            ),
        )
        val activity = launch()
        val status = activity.findViewById<TextView>(R.id.tvBridgePeripheralStatus)

        assertEquals(
            "蓝牙已连接 · obot-l6cLxTXx",
            status.text.toString(),
        )
        assertEquals(
            View.VISIBLE,
            activity.findViewById<View>(R.id.btnBridgeDisconnect).visibility,
        )
        assertEquals(
            View.GONE,
            activity.findViewById<View>(R.id.btnBridgeFirmwareUpgrade).visibility,
        )
        assertTrue(
            allViews(activity.window.decorView).filterIsInstance<TextView>()
                .none { it.text?.toString()?.contains("RSSI") == true },
        )
    }

    // 原 `usb mode wins over stale ble transport for panel classification` 用例（断言 USB 隐藏断开按钮）
    // 已随 t0212 AC-0004（USB 已连显示直连与板号并可断开/解绑）语义变更整体移除，
    // 新语义由 BridgePeripheralCardUiTest 独立覆盖。

    @Test
    fun `editing identity commits on focus loss and copying uses the displayed endpoint`() {
        val activity = launch()
        val name = activity.findViewById<EditText>(R.id.etBridgeDeviceName)
        name.requestFocus()
        name.setText("客厅手机")
        name.clearFocus()
        assertEquals("客厅手机", store().deviceConfig().deviceName)
        val address = activity.findViewById<TextView>(R.id.tvBridgeLanUrl)
        address.performClick()
        val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
        assertEquals(address.text.toString(), clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun `bridge home header shows launcher icon and health dot without settings entry`() {
        val activity = launch()
        idle()
        val icon = allViews(activity.window.decorView)
            .filterIsInstance<ImageView>()
            .single { it.contentDescription?.toString() == "欧宝图标" }
        val expectedBitmap = android.graphics.BitmapFactory.decodeResource(
            app().resources,
            R.mipmap.ic_launcher_foreground,
        )
        val actualBitmap = (icon.drawable as android.graphics.drawable.BitmapDrawable).bitmap
        assertEquals(expectedBitmap.width, actualBitmap.width)
        assertEquals(expectedBitmap.height, actualBitmap.height)
        for ((x, y) in listOf(
            0 to 0,
            expectedBitmap.width / 2 to expectedBitmap.height / 2,
            expectedBitmap.width - 1 to expectedBitmap.height - 1,
            expectedBitmap.width / 4 to expectedBitmap.height * 3 / 4,
        )) {
            assertEquals(
                "图标像素 ($x,$y) 须与启动图标前景一致",
                expectedBitmap.getPixel(x, y),
                actualBitmap.getPixel(x, y),
            )
        }
        assertEquals(null, icon.background)
        assertEquals(0, (icon.parent as ViewGroup).indexOfChild(icon))
        val healthDot = activity.findViewById<View>(R.id.vBridgeReadyDot)
        assertEquals(View.VISIBLE, healthDot.visibility)
        val expectedVersion = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName
        assertFalse("应用 versionName 不能为空", expectedVersion.isNullOrBlank())
        assertEquals("欧宝 v$expectedVersion", activity.findViewById<TextView>(R.id.tvBridgeTitle).text.toString())
        val headerBand = healthDot.parent as ViewGroup
        assertEquals(headerBand.childCount - 1, headerBand.indexOfChild(healthDot))
        assertTrue(com.obot.app.service.EdgeCapsuleOverlayController.isMainActivityVisible())
        assertFalse(
            allViews(activity.window.decorView).filterIsInstance<Button>().any { it.text.toString() == "设置" },
        )
    }

    @Test
    fun `capsule visibility owner is not cleared by previous activity stop`() {
        val mainOwner = Any()
        val bridgeOwner = Any()
        val controller = com.obot.app.service.EdgeCapsuleOverlayController
        controller.setMainActivityVisible(true, mainOwner)
        // 重定向切换：incoming 先置位，outgoing 后 stop 不得清掉 incoming 的标志。
        controller.setMainActivityVisible(true, bridgeOwner)
        controller.setMainActivityVisible(false, mainOwner)
        assertTrue(controller.isMainActivityVisible())
        controller.setMainActivityVisible(false, bridgeOwner)
        assertFalse(controller.isMainActivityVisible())
    }

    @Test
    fun `accessibility service label matches the app name`() {
        val context = RuntimeEnvironment.getApplication()
        assertEquals(
            context.getString(R.string.app_name),
            context.getString(R.string.accessibility_service_label),
        )
    }

    @Test
    fun `bound accessibility renders a completed disabled action that opens nothing`() {
        val activity = launch()
        idle()
        val action = activity.findViewById<Button>(R.id.btnBridgeAccessibilityAction)
        assertEquals("已开启", action.text.toString())
        assertFalse(action.isEnabled)
        action.performClick()
        assertEquals(null, shadowOf(activity as AppCompatActivity).nextStartedActivity)
    }

    @Test
    fun `missing permissions inherit card surface and identify accessibility authorization`() {
        BridgeHomeActivity.accessibilitySnapshotProvider = {
            AccessibilitySnapshot(
                serviceBound = false,
                enabledServices = "",
                hasWriteSecureSettings = false,
                notificationsEnabled = false,
            )
        }
        shadowOf(app().getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(app().packageName, false)
        shadowOf(app().getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        val activity = launch()
        idle()
        val optionalRows = activity.findViewById<android.view.ViewGroup>(R.id.llBridgePermissions)
        assertTrue(optionalRows.childCount > 0)
        assertEquals(null, optionalRows.getChildAt(0).background)
        for (id in listOf(R.id.rowBridgeAccessibility, R.id.rowBridgeBattery, R.id.rowBridgeNotification)) {
            val row = activity.findViewById<View>(id)
            assertEquals(View.VISIBLE, row.visibility)
            assertEquals(null, row.background)
        }
        assertEquals("去授权", activity.findViewById<Button>(R.id.btnBridgeAccessibilityAction).text.toString())
        val warning = activity.findViewById<TextView>(R.id.tvBridgeAccessibilityBlockerTitle)
        assertTrue(warning.text.startsWith("必需权限缺失："))
        assertTrue(warning.text.contains("无障碍模式权限"))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.cardBridgeAccessibilityBlocker).visibility)
    }

    @Test
    fun `bridge home shows identity readiness control and risk switch without chat or vlm entry`() {
        // t0179 前置就绪态：蓝牙开启且绑板权限齐备时才展示扫码/选板入口。
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        shadowOf(app()).grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
        )
        val activity = launch()
        assertTrue(activity.findViewById<TextView>(R.id.tvBridgeLanUrl).text.toString().startsWith("http://"))
        val allTexts = allViews(activity.window.decorView)
            .filterIsInstance<TextView>()
            .map { it.text?.toString().orEmpty() }
        assertFalse("极简首屏不得展示随机 device_id", allTexts.any { it.contains("device_id:") })
        // 已删五句与安全卡回归缺席断言：重新加回任一项须变红。
        for (removed in listOf(
            "电脑控制未开启", "电池优化：未加入白名单", "项可选权限",
            "risk_guard_enabled=true", "通知使用权设置", "安全与操作", "急停",
            "电脑控制已暂停", "当前无法取屏", "必选环境", "电池无限制",
        )) {
            assertFalse("极简首屏不得残留已删文案「$removed」", allTexts.any { it.contains(removed) })
        }

        assertEquals(
            "已开启",
            activity.findViewById<Button>(R.id.btnBridgeAccessibilityAction).text.toString(),
        )
        // 保活两行的精确状态与醒目样式由必需行用例双向锁定。
        assertEquals(
            "未连接",
            activity.findViewById<TextView>(R.id.tvBridgePeripheralStatus).text.toString(),
        )
        assertTrue(activity.findViewById<Button>(R.id.btnBridgeAccessibilityAction).text.isNotBlank())
        assertTrue(activity.findViewById<Button>(R.id.btnBridgeBatteryAction).text.isNotBlank())
        assertTrue(activity.findViewById<Button>(R.id.btnBridgeNotificationAction).text.isNotBlank())
        assertTrue(activity.findViewById<Button>(R.id.btnBridgeScanBoard).isShown)
        assertEquals(
            View.VISIBLE,
            activity.findViewById<View>(R.id.rowBridgePairingActions).visibility,
        )
        assertEquals(
            "未连接时不得出现固件升级入口",
            View.GONE,
            activity.findViewById<View>(R.id.btnBridgeFirmwareUpgrade).visibility,
        )

        assertFalse(activity.findViewById<SwitchMaterial>(R.id.swBridgeComputerControl).isChecked)
        assertTrue(activity.findViewById<SwitchMaterial>(R.id.swBridgeRiskGuard).isChecked)
        assertFalse(
            allViews(activity.window.decorView).filterIsInstance<Button>()
                .any { it.text.toString().contains("停止") },
        )

        val editTexts = allViews(activity.window.decorView)
            .filterIsInstance<EditText>()
            .map { it.id }
            .toSet()
        assertEquals(setOf(R.id.etBridgeDeviceName), editTexts)
        val texts = allViews(activity.window.decorView)
            .filterIsInstance<TextView>()
            .map { it.text?.toString().orEmpty() }
        assertFalse(texts.any { it.contains("大模型") || it.contains("VLM") || it.contains("唤醒词") })
        assertFalse(texts.any { it == "发送" || it.contains("输入任务") || it.contains("对话流") })
    }

    @Test
    fun `bluetooth preflight state prioritizes switch permission then location services`() {
        val scan = listOf(Manifest.permission.BLUETOOTH_SCAN)
        assertEquals(
            BluetoothPreflightState.BLUETOOTH_OFF,
            bluetoothPreflightState(
                connected = false,
                bluetoothEnabled = false,
                missingPermissions = scan,
                locationServicesEnabled = false,
            ),
        )
        assertEquals(
            BluetoothPreflightState.PERMISSION_MISSING,
            bluetoothPreflightState(
                connected = false,
                bluetoothEnabled = true,
                missingPermissions = scan,
                locationServicesEnabled = false,
            ),
        )
        assertEquals(
            BluetoothPreflightState.LOCATION_SERVICES_OFF,
            bluetoothPreflightState(
                connected = false,
                bluetoothEnabled = true,
                missingPermissions = emptyList(),
                locationServicesEnabled = false,
            ),
        )
        assertEquals(
            BluetoothPreflightState.READY,
            bluetoothPreflightState(
                connected = false,
                bluetoothEnabled = true,
                missingPermissions = emptyList(),
                locationServicesEnabled = true,
            ),
        )
        assertEquals(
            BluetoothPreflightState.READY,
            bluetoothPreflightState(
                connected = true,
                bluetoothEnabled = false,
                missingPermissions = scan,
                locationServicesEnabled = false,
            ),
        )
    }

    @Test
    fun `visible panel tracks bluetooth permission and location without resume and rechecks on return`() {
        val adapter = shadowOf(BluetoothAdapter.getDefaultAdapter())
        adapter.setEnabled(true)
        val permissions = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(app()).grantPermissions(*permissions)
        var location = true
        BridgeHomeActivity.locationServicesEnabledProvider = { location }
        val controller = Robolectric.buildActivity(BridgeHomeActivity::class.java).setup()
        val activity = controller.get()
        activities += activity
        val card = activity.findViewById<View>(R.id.cardBridgePeripheral)
        val warning = activity.findViewById<TextView>(R.id.tvBridgeAccessibilityBlockerTitle)
        fun checkRow(id: Int, label: String, missing: Boolean) {
            shadowOf(Looper.getMainLooper()).idleFor(1100, TimeUnit.MILLISECONDS)
            assertEquals(label, missing, warning.text.contains(label))
            assertEquals(label, if (missing) View.VISIBLE else View.GONE, activity.findViewById<View>(id).visibility)
            assertEquals(label, if (missing) View.GONE else View.VISIBLE, card.visibility)
        }
        idle()
        assertEquals(View.VISIBLE, card.visibility)
        for (enabled in listOf(false, true)) {
            adapter.setEnabled(enabled)
            app().sendBroadcast(Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(
                BluetoothAdapter.EXTRA_STATE, if (enabled) BluetoothAdapter.STATE_ON else BluetoothAdapter.STATE_OFF,
            ))
            checkRow(R.id.rowBridgeBluetoothSwitch, "蓝牙未开启", !enabled)
        }
        shadowOf(app()).denyPermissions(*permissions)
        checkRow(R.id.rowBridgeBluetoothPermission, "附近设备", true)
        shadowOf(app()).grantPermissions(*permissions)
        checkRow(R.id.rowBridgeBluetoothPermission, "附近设备", false)
        location = false
        checkRow(R.id.rowBridgeLocationService, "定位服务未开启", true)
        location = true
        checkRow(R.id.rowBridgeLocationService, "定位服务未开启", false)

        controller.pause().stop()
        location = false
        shadowOf(Looper.getMainLooper()).idleFor(1100, TimeUnit.MILLISECONDS)
        assertEquals(View.VISIBLE, card.visibility)
        controller.restart().start().resume()
        idle()
        assertEquals(View.GONE, card.visibility)
        assertTrue(warning.text.contains("定位服务未开启"))
    }

    @Test
    fun `bridge home with bluetooth off warns on top and hides peripheral card`() {
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(false)
        val activity = launch()
        idle()

        val warningText = activity.findViewById<TextView>(R.id.tvBridgeAccessibilityBlockerTitle).text.toString()
        assertTrue(warningText.contains("蓝牙未开启"))
        assertEquals(View.GONE, activity.findViewById<View>(R.id.cardBridgePeripheral).visibility)
        val action = activity.findViewById<Button>(R.id.btnBridgeBluetoothSwitchAction)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.rowBridgeBluetoothSwitch).visibility)
        assertEquals("去开启蓝牙", action.text.toString())

        action.performClick()
        idle()
        val intent = shadowOf(activity).nextStartedActivity
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, intent?.action)
    }

    @Test
    fun `bridge home without nearby device permission warns on top and hides peripheral card`() {
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        val activity = launch()
        idle()

        val warningText = activity.findViewById<TextView>(R.id.tvBridgeAccessibilityBlockerTitle).text.toString()
        assertTrue(warningText.contains("附近设备"))
        assertEquals(View.GONE, activity.findViewById<View>(R.id.cardBridgePeripheral).visibility)
        val action = activity.findViewById<Button>(R.id.btnBridgeBluetoothPermissionAction)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.rowBridgeBluetoothPermission).visibility)
        assertEquals("去授权", action.text.toString())

        action.performClick()
        idle()
        val requested = shadowOf(activity).lastRequestedPermission?.requestedPermissions?.toList().orEmpty()
        assertTrue(requested.contains(Manifest.permission.BLUETOOTH_SCAN))
        assertTrue(requested.contains(Manifest.permission.BLUETOOTH_CONNECT))
    }

    @Test
    fun `bridge home with location services off warns on top and hides peripheral card`() {
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        shadowOf(app()).grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
        )
        BridgeHomeActivity.locationServicesEnabledProvider = { false }
        val activity = launch()
        idle()

        val warningText = activity.findViewById<TextView>(R.id.tvBridgeAccessibilityBlockerTitle).text.toString()
        assertTrue(warningText.contains("定位服务未开启"))
        assertEquals(View.GONE, activity.findViewById<View>(R.id.cardBridgePeripheral).visibility)
        val action = activity.findViewById<Button>(R.id.btnBridgeLocationServiceAction)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.rowBridgeLocationService).visibility)
        assertEquals("去开启定位", action.text.toString())

        action.performClick()
        idle()
        val intent = shadowOf(activity).nextStartedActivity
        assertEquals(Settings.ACTION_LOCATION_SOURCE_SETTINGS, intent?.action)
    }

    @Test
    fun `rename and computer control toggle persist without wiping vlm profiles`() {
        val profile = VlmProfile(
            id = "p1",
            displayName = "DeepSeek",
            template = VlmTemplate.DEEPSEEK_OFFICIAL,
            baseUrl = "https://api.deepseek.com/v1",
            apiKey = "secret-key",
            model = "deepseek-chat",
        )
        val seeded = AgentConfig(
            vlmProfiles = listOf(profile),
            activeVlmProfileId = profile.id,
            deviceName = "旧名字",
            apiPort = 18765,
        )
        store().saveConfig(seeded)
        val activity = launch()

        // 首屏必须回填持久化的设备名；分组已随 t0181 移除。
        assertEquals(
            "旧名字",
            activity.findViewById<EditText>(R.id.etBridgeDeviceName).text.toString(),
        )
        activity.findViewById<EditText>(R.id.etBridgeDeviceName).setText("桥-02")
        activity.findViewById<Button>(R.id.btnBridgeSaveIdentity).performClick()
        await { store().loadConfig().deviceName == "桥-02" }

        activity.findViewById<SwitchMaterial>(R.id.swBridgeComputerControl).performClick()
        await { store().loadConfig().apiEnabled }
        idle()

        val saved = store().loadConfig()
        assertEquals(listOf(profile), saved.vlmProfiles)
        assertEquals(profile.id, saved.activeVlmProfileId)
        assertEquals(18765, saved.apiPort)
        assertTrue(activity.findViewById<TextView>(R.id.tvBridgeLanUrl).text.toString().contains("18765"))
        assertTrue(activity.findViewById<SwitchMaterial>(R.id.swBridgeComputerControl).isChecked)
    }

    @Test
    fun `switch info buttons open meaning dialogs`() {
        val activity = launch()
        idle()
        activity.findViewById<Button>(R.id.btnBridgeRiskInfo).performClick()
        idle()
        val riskDialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(riskDialog.findViewById<TextView>(android.R.id.message).let { (it as TextView).text.toString().contains("密码框") })
        riskDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        activity.findViewById<Button>(R.id.btnBridgeLanInfo).performClick()
        idle()
        val lanDialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(lanDialog.findViewById<TextView>(android.R.id.message).let { (it as TextView).text.toString().contains("广播") })
        // 说明按钮须紧贴对应文字右侧、位于标签与开关之间。
        fun assertInfoBetween(labelId: Int, infoId: Int, switchId: Int) {
            val parent = activity.findViewById<View>(infoId).parent as ViewGroup
            assertTrue(parent.indexOfChild(activity.findViewById<View>(labelId)) < parent.indexOfChild(activity.findViewById<View>(infoId)))
            assertTrue(parent.indexOfChild(activity.findViewById<View>(infoId)) < parent.indexOfChild(activity.findViewById<View>(switchId)))
        }
        assertInfoBetween(R.id.tvBridgeLanLabel, R.id.btnBridgeLanInfo, R.id.swBridgeComputerControl)
        assertInfoBetween(R.id.tvBridgeRiskLabel, R.id.btnBridgeRiskInfo, R.id.swBridgeRiskGuard)
    }

    @Test
    fun `device name edit button selects all current text`() {
        val activity = launch()
        val name = activity.findViewById<EditText>(R.id.etBridgeDeviceName)
        val current = store().deviceConfig().deviceName
        name.setText(current)
        activity.findViewById<Button>(R.id.btnBridgeSaveIdentity).performClick()
        idle()
        assertEquals(0, name.selectionStart)
        assertEquals(current.length, name.selectionEnd)
    }

    @Test
    fun `switches use light off track and white thumb`() {
        val activity = launch()
        val lanSwitch = activity.findViewById<SwitchMaterial>(R.id.swBridgeComputerControl)
        assertFalse(lanSwitch.isChecked)
        assertEquals(
            android.graphics.Color.parseColor("#E4E4E7"),
            lanSwitch.trackTintList?.defaultColor,
        )
        assertEquals(
            android.graphics.Color.WHITE,
            lanSwitch.thumbTintList?.defaultColor,
        )
    }

    @Test
    fun `must permissions card sits above peripheral card`() {
        val activity = launch()
        idle()
        val mustCard = activity.findViewById<View>(R.id.cardBridgeMustPermissions)
        val peripheralCard = activity.findViewById<View>(R.id.cardBridgePeripheral)
        val parent = mustCard.parent as ViewGroup
        assertEquals(parent, peripheralCard.parent)
        assertTrue(parent.indexOfChild(mustCard) < parent.indexOfChild(peripheralCard))
    }

    @Test
    fun `risk switch turning off asks confirmation and persists the same field`() {
        val activity = launch()
        val riskSwitch = activity.findViewById<SwitchMaterial>(R.id.swBridgeRiskGuard)
        assertTrue(riskSwitch.isChecked)
        riskSwitch.performClick()
        idle()
        val cancelDialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
        cancelDialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertTrue(store().loadConfig().riskGuardEnabled)
        assertTrue(riskSwitch.isChecked)

        riskSwitch.performClick()
        idle()
        val confirmDialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
        confirmDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        await { !store().loadConfig().riskGuardEnabled }
        assertFalse(riskSwitch.isChecked)

        riskSwitch.performClick()
        idle()
        await { store().loadConfig().riskGuardEnabled }
        assertTrue(riskSwitch.isChecked)
    }

    @Test
    fun `required permissions hide when ready and highlight missing actions in red`() {
        val power = app().getSystemService(PowerManager::class.java)
        val notifications = app().getSystemService(NotificationManager::class.java)
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        shadowOf(app()).grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
        )

        shadowOf(power).setIgnoringBatteryOptimizations(app().packageName, true)
        shadowOf(notifications).setNotificationsEnabled(true)
        val whitelisted = launch()
        // 必须权限全齐：卡与各行全部隐藏。
        assertEquals(View.GONE, whitelisted.findViewById<View>(R.id.cardBridgeMustPermissions).visibility)
        assertEquals(View.GONE, whitelisted.findViewById<View>(R.id.tvBridgeMustTitle).visibility)
        assertEquals(View.GONE, whitelisted.findViewById<View>(R.id.rowBridgeBattery).visibility)
        whitelisted.finish()

        shadowOf(power).setIgnoringBatteryOptimizations(app().packageName, false)
        shadowOf(notifications).setNotificationsEnabled(false)
        val cold = launch()
        assertEquals(View.VISIBLE, cold.findViewById<View>(R.id.cardBridgeMustPermissions).visibility)
        assertEquals(View.VISIBLE, cold.findViewById<View>(R.id.rowBridgeBattery).visibility)
        assertEquals(
            ContextCompat.getColor(app(), R.color.danger_accent),
            cold.findViewById<Button>(R.id.btnBridgeBatteryAction).currentTextColor,
        )
        assertEquals(
            ContextCompat.getColor(app(), R.color.danger_accent),
            androidx.core.widget.ImageViewCompat.getImageTintList(
                cold.findViewById<ImageView>(R.id.ivBridgeBatteryIcon),
            )?.defaultColor,
        )
        assertEquals(
            ContextCompat.getColor(app(), R.color.danger_accent),
            (cold.findViewById<Button>(R.id.btnBridgeBatteryAction) as com.google.android.material.button.MaterialButton).iconTint?.defaultColor,
        )
        val warningText = cold.findViewById<TextView>(R.id.tvBridgeAccessibilityBlockerTitle).text.toString()
        assertTrue(warningText.contains("忽略电池优化"))
        assertTrue(warningText.contains("后台通知"))
        assertEquals(
            ContextCompat.getColor(app(), R.color.danger_accent),
            cold.findViewById<View>(R.id.vBridgeReadyDot).backgroundTintList?.defaultColor,
        )
    }

    @Test
    fun `warning card names notification blocker precisely and input blocker keeps dot red`() {
        val power = app().getSystemService(PowerManager::class.java)
        val notifications = app().getSystemService(NotificationManager::class.java)
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        shadowOf(app()).grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
        )
        shadowOf(power).setIgnoringBatteryOptimizations(app().packageName, true)
        StandaloneAgentHost.installTestPeripheralSnapshot(
            PeripheralStatusSnapshot(
                connected = true, hidReady = true, transport = ControlTransport.BLE_GATT,
                deviceName = "obot-00003F2A", linkSummary = "RSSI -51 dBm",
            ),
        )

        // 仅通知未就绪：警告清单精确只含后台通知。
        shadowOf(notifications).setNotificationsEnabled(false)
        val notifBlocked = launch()
        assertEquals(
            "必需权限缺失：后台通知",
            notifBlocked.findViewById<TextView>(R.id.tvBridgeAccessibilityBlockerTitle).text.toString(),
        )
        notifBlocked.finish()

        // 已连但输入未就绪：必须权限全齐警告卡消失，状态灯仍红，外设卡可见并显示连接摘要。
        shadowOf(notifications).setNotificationsEnabled(true)
        StandaloneAgentHost.installTestPeripheralSnapshot(
            PeripheralStatusSnapshot(
                connected = true, hidReady = false, transport = ControlTransport.BLE_GATT,
                deviceName = "obot-00003F2A", linkSummary = "蓝牙已连接",
            ),
        )
        val inputBlocked = launch()
        assertEquals(
            View.GONE,
            inputBlocked.findViewById<View>(R.id.cardBridgeAccessibilityBlocker).visibility,
        )
        assertEquals(
            View.VISIBLE,
            inputBlocked.findViewById<View>(R.id.cardBridgePeripheral).visibility,
        )
        assertEquals(
            ContextCompat.getColor(app(), R.color.danger_accent),
            inputBlocked.findViewById<View>(R.id.vBridgeReadyDot).backgroundTintList?.defaultColor,
        )
        inputBlocked.finish()
    }

    @Test
    fun `cold start panel shows bonded board id when disconnected`() {
        shadowOf(app()).grantPermissions(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
        )
        val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
        shadowOf(adapter).setEnabled(true)
        val bonded = adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF")
        shadowOf(bonded).setName("obot-CcNADXFr")
        shadowOf(adapter).setBondedDevices(setOf(bonded))
        val activity = launch()
        idle()
        val status = activity.findViewById<TextView>(R.id.tvBridgePeripheralStatus).text.toString()
        assertTrue("冷启已绑未连须回读已绑板号，实际=$status", status.contains("已绑板 obot-CcNADXFr"))
    }

    // 原 `connected usb peripheral shows wired summary and firmware upgrade only` 用例（断言 USB 隐藏断开按钮）
    // 已随 t0212 AC-0004/AC-0005 语义变更整体移除，新语义由 BridgePeripheralCardUiTest 独立覆盖。

    @Test
    fun `connected ble peripheral shows broadcast name once and no upgrade entry for unknown version`() {
        val snapshot = PeripheralStatusSnapshot(
            connected = true,
            transport = ControlTransport.BLE_GATT,
            linkSummary = "RSSI -51 dBm",
            deviceName = "obot-00003F2A",
        )
        StandaloneAgentHost.installTestPeripheralSnapshot(snapshot)
        val activity = launch()

        assertEquals(
            "蓝牙已连接 · obot-00003F2A",
            activity.findViewById<TextView>(R.id.tvBridgePeripheralStatus).text.toString(),
        )
        assertEquals(
            View.GONE,
            activity.findViewById<View>(R.id.btnBridgeFirmwareUpgrade).visibility,
        )
        assertEquals(
            View.GONE,
            activity.findViewById<View>(R.id.rowBridgePairingActions).visibility,
        )

        // 设备名为空时由 board_id 回退展示板号。
        StandaloneAgentHost.installTestPeripheralSnapshot(
            snapshot.copy(deviceName = "", boardId = "obot-009F8E7D"),
        )
        idle()
        assertEquals(
            "蓝牙已连接 · obot-009F8E7D",
            activity.findViewById<TextView>(R.id.tvBridgePeripheralStatus).text.toString(),
        )

        // 无分隔符的完整广播名同样只展示一次完整标识。
        StandaloneAgentHost.installTestPeripheralSnapshot(
            snapshot.copy(deviceName = "obot-ABCDEFGH"),
        )
        idle()
        assertEquals(
            "蓝牙已连接 · obot-ABCDEFGH",
            activity.findViewById<TextView>(R.id.tvBridgePeripheralStatus).text.toString(),
        )
    }

    @Test
    fun `firmware upgrade entry hidden for unknown board profile`() {
        StandaloneAgentHost.installTestPeripheralSnapshot(
            PeripheralStatusSnapshot(
                connected = true,
                transport = ControlTransport.BLE_GATT,
                fwVersion = "0.4.0",
                boardProfile = "",
            ),
        )
        val activity = launch()
        assertEquals(
            "画像未知不得显示升级入口",
            View.GONE,
            activity.findViewById<View>(R.id.btnBridgeFirmwareUpgrade).visibility,
        )
        assertFalse(StandaloneAgentHost.otaState.value.active)
    }

    @Test
    fun `risk guard switch reflects both persisted branches`() {
        store().saveConfig(AgentConfig(riskGuardEnabled = false))
        val closed = launch()
        assertFalse(closed.findViewById<SwitchMaterial>(R.id.swBridgeRiskGuard).isChecked)
        closed.finish()

        store().saveConfig(AgentConfig(riskGuardEnabled = true))
        val opened = launch()
        assertTrue(opened.findViewById<SwitchMaterial>(R.id.swBridgeRiskGuard).isChecked)
    }

    @Test
    fun `bridge home automatically refreshes displayed lan url when network changes`() {
        var activeIp = "192.168.31.15"
        OpenApiEndpoints.networkInterfacesProvider = { listOf("wlan0" to listOf(activeIp)) }
        val activity = launch()
        idle()
        assertEquals("http://192.168.31.15:8765", activity.findViewById<TextView>(R.id.tvBridgeLanUrl).text.toString())

        activeIp = "192.168.31.88"
        OpenApiServiceHost.notifyNetworkChangedForTest()
        idle()
        assertEquals("http://192.168.31.88:8765", activity.findViewById<TextView>(R.id.tvBridgeLanUrl).text.toString())

        // 即使未开启电脑控制，停留期间系统 ConnectivityManager 回调也会刷新展示 URL。
        val cm = app().getSystemService(android.net.ConnectivityManager::class.java)
        val callback = shadowOf(cm).networkCallbacks.last()
        activeIp = "192.168.31.123"
        callback.onLinkPropertiesChanged(
            org.robolectric.shadows.ShadowNetwork.newInstance(103),
            android.net.LinkProperties(),
        )
        idle()
        assertEquals("http://192.168.31.123:8765", activity.findViewById<TextView>(R.id.tvBridgeLanUrl).text.toString())
    }

    @Test
    fun `warning card lists missing must permissions whenever any is missing`() {
        val freePort = java.net.ServerSocket(0).use { it.localPort }
        OpenApiServiceHost.secretStoreFactory = { secrets }
        store().saveConfig(store().deviceConfig().copy(apiEnabled = true, apiPort = freePort))

        // 1) 电脑控制已开启但无障碍未绑定（无 WRITE_SECURE_SETTINGS）：不得谎报可直接访问 /v1/health，必须置顶阻断横幅。
        BridgeHomeActivity.accessibilitySnapshotProvider = {
            AccessibilitySnapshot(
                serviceBound = false,
                enabledServices = "",
                hasWriteSecureSettings = false,
                notificationsEnabled = false,
            )
        }
        val blocked = launch()
        idle()
        val warningText = blocked.findViewById<TextView>(R.id.tvBridgeAccessibilityBlockerTitle).text.toString()
        assertTrue(warningText.startsWith("必需权限缺失：无障碍模式权限"))
        assertEquals(
            ContextCompat.getColor(app(), R.color.danger_accent),
            blocked.findViewById<View>(R.id.vBridgeReadyDot).backgroundTintList?.defaultColor,
        )
        val banner = blocked.findViewById<View>(R.id.cardBridgeAccessibilityBlocker)
        assertEquals(View.VISIBLE, banner.visibility)
        blocked.findViewById<Button>(R.id.btnBridgeAccessibilityAction).performClick()
        idle()
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, shadowOf(blocked).nextStartedActivity?.action)
        blocked.finish()

        // 2) 电脑控制已开启且端口真正在监听：显示 /v1/health 且置顶阻断横幅隐藏。
        OpenApiServiceHost.accessibilityBoundProbe = { true }
        assertTrue(OpenApiServiceHost.sync(app(), store()))
        BridgeHomeActivity.accessibilitySnapshotProvider = {
            AccessibilitySnapshot(
                serviceBound = true,
                enabledServices = "com.obot.app/.service.ObotAccessibilityService",
                hasWriteSecureSettings = true,
                notificationsEnabled = true,
            )
        }
        val listening = launch()
        idle()
        // 已绑定后无障碍必须行隐藏（警告卡仍可能因其他必须项缺失而显示）。
        assertEquals(View.GONE, listening.findViewById<View>(R.id.rowBridgeAccessibility).visibility)
        listening.finish()

        OpenApiServiceHost.stop()

        // 4) 电脑控制未开启且无障碍未绑定：置顶阻断横幅同样显示（不再被开关状态门控）。
        store().saveConfig(store().deviceConfig().copy(apiEnabled = false))
        BridgeHomeActivity.accessibilitySnapshotProvider = {
            AccessibilitySnapshot(
                serviceBound = false,
                enabledServices = "",
                hasWriteSecureSettings = false,
                notificationsEnabled = true,
            )
        }
        val controlOff = launch()
        idle()
        assertEquals(View.VISIBLE, controlOff.findViewById<View>(R.id.cardBridgeAccessibilityBlocker).visibility)
    }

    @Test
    fun `bridge home write secure settings distinguishes registered vs unregistered and does not auto rebind on resume`() {
        store().saveConfig(store().deviceConfig().copy(apiEnabled = true))
        val component = com.obot.app.service.AccessibilitySelfHeal.componentName(app())
        var registered = false
        BridgeHomeActivity.accessibilitySnapshotProvider = {
            AccessibilitySnapshot(
                serviceBound = false,
                enabledServices = if (registered) component else "",
                hasWriteSecureSettings = true,
                notificationsEnabled = false,
            )
        }
        val controller = Robolectric.buildActivity(BridgeHomeActivity::class.java).setup()
        activities += controller.get()
        val activity = controller.get()
        idle()

        // onResume 不得擅自静默写回 ENABLED_ACCESSIBILITY_SERVICES。
        assertEquals(
            null,
            Settings.Secure.getString(app().contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
        )
        val unregisteredWarning = activity.findViewById<TextView>(R.id.tvBridgeAccessibilityBlockerTitle).text.toString()
        assertTrue(unregisteredWarning.contains("无障碍模式权限"))
        assertEquals("去授权", activity.findViewById<Button>(R.id.btnBridgeAccessibilityAction).text.toString())

        // 切换为已登记未绑定：显示已登记自愈文案，且 onResume 仍不得静默写入系统设置。
        registered = true
        controller.pause().resume()
        idle()
        assertEquals(
            null,
            Settings.Secure.getString(app().contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
        )
        assertTrue(
            activity.findViewById<TextView>(R.id.tvBridgeAccessibilityBlockerTitle).text.toString()
                .contains("无障碍模式权限"),
        )
        assertEquals("一键自愈", activity.findViewById<Button>(R.id.btnBridgeAccessibilityAction).text.toString())

        // 点击必须权限行动作即可一键写回组件重绑（不跳转系统设置）。
        shadowOf(app()).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        activity.findViewById<Button>(R.id.btnBridgeAccessibilityAction).performClick()
        idle()
        assertEquals(null, shadowOf(activity).nextStartedActivity)
        assertTrue(
            com.obot.app.service.AccessibilitySelfHeal.isRegistered(
                Settings.Secure.getString(app().contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                component,
            ),
        )
    }

    @Test
    fun `in place accessibility rebind transitions bridge home from blocker banner to live health url`() {
        val freePort = java.net.ServerSocket(0).use { it.localPort }
        OpenApiServiceHost.secretStoreFactory = { secrets }
        store().saveConfig(store().deviceConfig().copy(apiEnabled = true, apiPort = freePort))
        shadowOf(app()).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        BridgeHomeActivity.accessibilitySnapshotProvider = { ctx ->
            com.obot.app.service.AccessibilitySelfHeal.snapshot(
                ctx,
                Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            )
        }
        val activity = launch()
        idle()

        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.cardBridgeAccessibilityBlocker).visibility)
        assertTrue(
            activity.findViewById<TextView>(R.id.tvBridgeAccessibilityBlockerTitle).text.toString()
                .contains("无障碍模式权限"),
        )

        activity.findViewById<Button>(R.id.btnBridgeAccessibilityAction).performClick()
        idle()

        // 模拟系统重绑回调 ObotAccessibilityService.onServiceConnected()，界面须原地自动刷新至真实监听态。
        val svcCtrl = Robolectric.buildService(com.obot.app.service.ObotAccessibilityService::class.java).create()
        try {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Void>(svcCtrl.get(), "onServiceConnected")
            await {
                OpenApiServiceHost.isRunning() &&
                    activity.findViewById<View>(R.id.rowBridgeAccessibility).visibility == View.GONE
            }
            assertEquals(View.GONE, activity.findViewById<View>(R.id.rowBridgeAccessibility).visibility)
        } finally {
            svcCtrl.get().stopSharing()
            svcCtrl.destroy()
            OpenApiServiceHost.resetForTest()
            idle()
        }
    }

    @Test
    fun `bridge home onResume triggers auto reconnect and respects manual disconnect`() {
        shadowOf(app()).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        com.obot.app.service.AutoRecoveryPreferences.markPeripheralConnected(app())
        store().saveConfig(store().deviceConfig())

        val attempted = java.util.concurrent.CopyOnWriteArrayList<String>()
        val queue = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
        StandaloneAgentHost.bondedPeripheralChecker = { true }
        StandaloneAgentHost.autoReconnectScheduler = { _, task ->
            queue += task
            ({})
        }
        StandaloneAgentHost.autoReconnectConnector = { _ ->
            attempted += "attempt"
            com.obot.app.agent.PeripheralStatusSnapshot(
                connected = true,
                hidReady = true,
                mode = com.obot.app.bridge.HidMode.BLE_ABS,
            )
        }

        // 1) 初始缺 BLUETOOTH_CONNECT 权限打开首屏不调度；补授权限后切回前台立即调度（含免口令空 Token）。
        val controller = Robolectric.buildActivity(BridgeHomeActivity::class.java).setup()
        activities += controller.get()
        idle()
        assertEquals("缺蓝牙权限时 BridgeHomeActivity.onResume 不得调度", 0, queue.size)

        shadowOf(app()).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        controller.pause().resume()
        idle()
        assertEquals("补授权限回到 BridgeHomeActivity 必须调度自动重连", 1, queue.size)
        queue.last().invoke()
        assertEquals(listOf("attempt"), attempted)

        // 2) 未绑定无障碍时由 BridgeHomeActivity 持有蓝牙监听：STATE_ON 仍自动触发，resetForTest() 后注销失效。
        app().sendBroadcast(
            android.content.Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_ON),
        )
        idle()
        StandaloneAgentHost.awaitReconnectExecutorForTest()
        assertEquals("仅激活极简面板也应接收 STATE_ON 唤醒重连", 2, queue.size)

        // 3) 手动断开后再从后台回到极简面板：遵守手动断开约束，不得越权自动重连。
        StandaloneAgentHost.disconnectPeripheral()
        val sizeAfterDisconnect = queue.size
        controller.pause().resume()
        idle()
        assertEquals("手动断开后回到 BridgeHomeActivity 不得触发重连", sizeAfterDisconnect, queue.size)

        // 4) resetForTest() 必须可靠注销动态蓝牙监听器。
        StandaloneAgentHost.resetForTest()
        com.obot.app.service.AutoRecoveryPreferences.markPeripheralConnected(app())
        StandaloneAgentHost.bondedPeripheralChecker = { true }
        val afterResetCount = queue.size
        StandaloneAgentHost.autoReconnectScheduler = { _, task ->
            queue += task
            ({})
        }
        app().sendBroadcast(
            android.content.Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_ON),
        )
        idle()
        StandaloneAgentHost.awaitReconnectExecutorForTest()
        assertEquals("resetForTest() 注销监听后不再响应蓝牙广播", afterResetCount, queue.size)
    }

    @Test
    fun `minimal panel never prompts for peripheral token when disconnected or auth fails`() {
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        shadowOf(app()).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        StandaloneAgentHost.installTestPeripheralSnapshot(
            PeripheralStatusSnapshot(
                connected = false,
                hidReady = false,
                lastError = "外设鉴权或通信失败：BLE 鉴权失败",
            ),
        )
        val controller = Robolectric.buildActivity(BridgeHomeActivity::class.java).setup()
        val activity = controller.get()
        idle()
        val root = activity.findViewById<android.view.View>(android.R.id.content)
        val texts = mutableListOf<String>()
        fun collect(v: android.view.View) {
            if (v is TextView) texts += v.text?.toString().orEmpty()
            if (v is android.widget.EditText) texts += v.hint?.toString().orEmpty()
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) collect(v.getChildAt(i))
            }
        }
        collect(root)
        val joined = texts.joinToString("\n")
        assertFalse("面板不应出现外设鉴权口令提示: $joined", joined.contains("外设鉴权口令"))
        assertFalse("面板不应出现 HID Token 提示: $joined", joined.contains("HID Token"))
        assertFalse("面板不应提示填写口令: $joined", joined.contains("填写口令"))
        controller.pause().stop().destroy()
    }

    @Test
    fun `bridge home auto connects target board when ACTION_BOND_STATE_CHANGED reaches BOND_BONDED`() {
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        shadowOf(app()).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        val connectedTargets = java.util.concurrent.CopyOnWriteArrayList<String>()
        val done = java.util.concurrent.CountDownLatch(1)
        BridgeHomeActivity.boardConnector = { _, address ->
            connectedTargets += address
            done.countDown()
            PeripheralStatusSnapshot(
                connected = true,
                hidReady = true,
                mode = HidMode.BLE_ABS,
                transport = ControlTransport.BLE_GATT,
                boardId = "obot-l6cLxTXx",
                linkSummary = "BLE 已连接",
            )
        }
        val controller = Robolectric.buildActivity(BridgeHomeActivity::class.java).setup()
        val activity = controller.get()
        idle()

        val field = BridgeHomeActivity::class.java.getDeclaredField("pendingBondAddress")
        field.isAccessible = true
        field.set(activity, "AA:BB:CC:DD:EE:49")

        val adapter = BluetoothAdapter.getDefaultAdapter()
        val otherDevice = adapter.getRemoteDevice("11:22:33:44:55:66")
        val targetDevice = adapter.getRemoteDevice("AA:BB:CC:DD:EE:49")
        // 非目标设备配对成功不得误连
        app().sendBroadcast(
            android.content.Intent(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, otherDevice as android.os.Parcelable)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, android.bluetooth.BluetoothDevice.BOND_BONDED),
        )
        idle()
        assertTrue("其他设备配对不得误触发连接", connectedTargets.isEmpty())

        // 目标板配对成功应立即自动建连并清 pendingBondAddress
        app().sendBroadcast(
            android.content.Intent(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, targetDevice as android.os.Parcelable)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, android.bluetooth.BluetoothDevice.BOND_BONDED),
        )
        idle()
        assertTrue(done.await(3, java.util.concurrent.TimeUnit.SECONDS))
        idle()
        assertEquals(listOf("AA:BB:CC:DD:EE:49"), connectedTargets)
        assertEquals(null, field.get(activity))

        // 目标板配对中途取消/失败（BOND_BONDING -> BOND_NONE）：清 pendingBondAddress 且不误连
        field.set(activity, "AA:BB:CC:DD:EE:49")
        app().sendBroadcast(
            android.content.Intent(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, targetDevice as android.os.Parcelable)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, android.bluetooth.BluetoothDevice.BOND_BONDING)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, android.bluetooth.BluetoothDevice.BOND_NONE),
        )
        idle()
        assertEquals(null, field.get(activity))
        assertEquals(listOf("AA:BB:CC:DD:EE:49"), connectedTargets)
        controller.pause().stop().destroy()
    }

    @Test
    fun `selecting already bonded board clears pendingBondAddress so manual disconnect is respected on resume`() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        shadowOf(adapter).setEnabled(true)
        shadowOf(app()).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        val bonded = adapter.getRemoteDevice("AA:BB:CC:DD:EE:49")
        shadowOf(bonded).setName("obot-l6cLxTXx")
        shadowOf(bonded).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        shadowOf(adapter).setBondedDevices(setOf(bonded))

        val connectCalls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val firstDone = java.util.concurrent.CountDownLatch(1)
        BridgeHomeActivity.boardConnector = { _, address ->
            connectCalls += address
            firstDone.countDown()
            PeripheralStatusSnapshot(
                connected = true,
                hidReady = true,
                mode = HidMode.BLE_ABS,
                transport = ControlTransport.BLE_GATT,
                boardId = "obot-l6cLxTXx",
                deviceAddress = address,
                linkSummary = "BLE 已连接",
            )
        }
        val controller = Robolectric.buildActivity(BridgeHomeActivity::class.java).setup()
        val activity = controller.get()
        idle()

        val startBonding = BridgeHomeActivity::class.java.getDeclaredMethod("startBoardBonding", String::class.java)
        startBonding.isAccessible = true
        startBonding.invoke(activity, "AA:BB:CC:DD:EE:49")
        idle()
        assertTrue(firstDone.await(3, java.util.concurrent.TimeUnit.SECONDS))
        idle()

        val field = BridgeHomeActivity::class.java.getDeclaredField("pendingBondAddress")
        field.isAccessible = true
        assertEquals("已配对直连后必须立即清零 pendingBondAddress", null, field.get(activity))
        assertEquals(listOf("AA:BB:CC:DD:EE:49"), connectCalls)

        // 手动断开后再切回前台，不得因残留 pendingBondAddress 绕过手动断开门禁再次建连。
        StandaloneAgentHost.disconnectPeripheral()
        controller.pause().resume()
        idle()
        assertEquals(listOf("AA:BB:CC:DD:EE:49"), connectCalls)
        controller.pause().stop().destroy()
    }

    @Test
    fun `minimal panel fixes header outside scroll and hides microphone permission row`() {
        val activity = launch()
        idle()
        val header = activity.findViewById<View>(R.id.llBridgeHeaderBand)
        val scroll = allViews(activity.window.decorView).filterIsInstance<android.widget.ScrollView>().single()
        assertFalse("吸顶头部不得位于滚动容器内部", allViews(scroll).contains(header))
        assertTrue("卡片内容应在滚动容器内", allViews(scroll).contains(activity.findViewById(R.id.cardBridgeIdentity)))
        assertTrue("权限卡片应在滚动容器内", allViews(scroll).contains(activity.findViewById(R.id.cardBridgePermissions)))
        val permissions = activity.findViewById<View>(R.id.llBridgePermissions)
        assertFalse(
            "极简面板不得展示麦克风录音权限行",
            allViews(permissions).any { it.tag?.toString() == PermissionCenterUi.TAG_ROW_PREFIX + "microphone_record" },
        )
        listOf(
            "media_all", "files_all", "contacts_read", "sms_read",
            "camera_capture", "location", "call_phone", "notification_listener",
        ).forEach { rowId ->
            assertTrue(
                "极简面板缺少权限行 $rowId",
                allViews(permissions).any { it.tag?.toString() == PermissionCenterUi.TAG_ROW_PREFIX + rowId },
            )
        }
    }

    @Test
    @Config(sdk = [35])
    fun `bridge home content root consumes system bars cutout and ime insets`() {
        val activity = launch()
        idle()
        val root = activity.findViewById<View>(android.R.id.content)
        val insets = android.view.WindowInsets.Builder()
            .setInsets(
                android.view.WindowInsets.Type.statusBars(),
                android.graphics.Insets.of(0, 80, 0, 0),
            )
            .setInsets(
                android.view.WindowInsets.Type.displayCutout(),
                android.graphics.Insets.of(0, 20, 0, 0),
            )
            .setInsets(
                android.view.WindowInsets.Type.navigationBars(),
                android.graphics.Insets.of(0, 0, 0, 60),
            )
            .setInsets(
                android.view.WindowInsets.Type.ime(),
                android.graphics.Insets.of(0, 0, 0, 120),
            )
            .build()
        root.dispatchApplyWindowInsets(insets)
        assertTrue("顶部安全区应覆盖状态栏/挖孔：${root.paddingTop}", root.paddingTop >= 80)
        assertTrue("底部安全区应覆盖导航栏/IME：${root.paddingBottom}", root.paddingBottom >= 120)
    }
}
