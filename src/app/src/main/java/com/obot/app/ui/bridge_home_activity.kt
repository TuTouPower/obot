package com.obot.app.ui

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.inputmethod.EditorInfo
import android.content.res.ColorStateList
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import com.obot.app.R
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.AndroidKeystoreSecretStore
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.PeripheralStatusSnapshot
import com.obot.app.agent.PeripheralUnpairOutcome
import com.obot.app.agent.SecretStore
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.api.LanNetworkMonitor
import com.obot.app.api.OpenApiEndpoints
import com.obot.app.api.OpenApiServiceHost
import com.obot.app.bridge.BleDeviceDiscovery
import com.obot.app.bridge.FirmwareUpdateAvailability
import com.obot.app.service.AccessibilitySelfHeal
import com.obot.app.service.AccessibilitySnapshot
import com.obot.app.service.ObotAccessibilityService
import com.obot.app.service.SelfHealAction
import com.obot.app.service.SelfHealDecision
import com.obot.app.service.SharingNotification
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 未连外设时的蓝牙前置状态（t0179）：按「蓝牙开关 → 蓝牙权限 → 系统定位服务」
 * 优先级呈现，就绪后才展示扫码绑板/选板入口；已连外设恒为就绪。
 */
internal enum class BluetoothPreflightState {
    BLUETOOTH_OFF,
    PERMISSION_MISSING,
    LOCATION_SERVICES_OFF,
    READY,
}

internal fun bluetoothPreflightState(
    connected: Boolean,
    bluetoothEnabled: Boolean,
    missingPermissions: List<String>,
    locationServicesEnabled: Boolean,
): BluetoothPreflightState = when {
    connected -> BluetoothPreflightState.READY
    !bluetoothEnabled -> BluetoothPreflightState.BLUETOOTH_OFF
    missingPermissions.isNotEmpty() -> BluetoothPreflightState.PERMISSION_MISSING
    !locationServicesEnabled -> BluetoothPreflightState.LOCATION_SERVICES_OFF
    else -> BluetoothPreflightState.READY
}

/**
 * standalone 极简模式的一屏受控首屏：
 * 头部图标与健康状态灯；设备身份、局域网地址与被控/安全拦截开关；外设；必须权限；可选权限。
 * 不提供单聊对话流、端侧 VLM 配置或唤醒词入口，只做外部电脑 Agent 的执行端。
 */
class BridgeHomeActivity : AppCompatActivity() {
    private val store by lazy {
        val secrets = secretStoreFactory?.invoke(this) ?: AndroidKeystoreSecretStore(this)
        LocalAgentStore(this, secrets)
    }
    private var boardSheet: BottomSheetDialog? = null
    private val boardScanner = BoardBleScanner(this)
    private var pendingBondAddress: String? = null
    private val recentlyRemovedBondAddresses = mutableSetOf<String>()
    private var lastCardModel: PeripheralCardModel? = null
    private var unpairInFlight = false
    private var bondReceiverRegistered = false
    private var pendingPermissionAction: (() -> Unit)? = null
    private val bondStateReceiver = buildBondStateReceiver(
        onBonded = { address ->
            recentlyRemovedBondAddresses.remove(address)
            if (pendingBondAddress?.equals(address, ignoreCase = true) == true) {
                pendingBondAddress = null
                connectBoard(address, "配对成功，正在建立控制通道…")
            } else {
                render()
            }
        },
        onBondCleared = { address ->
            recentlyRemovedBondAddresses.remove(address)
            if (pendingBondAddress?.equals(address, ignoreCase = true) == true) {
                pendingBondAddress = null
                setActionStatus("蓝牙配对未完成，可重新选择设备重试。")
            }
            render()
        },
    )
    /** render 同步开关状态时抑制监听，避免程序化回填再次触发保存。 */
    private var syncingControlSwitch = false
    private var syncingRiskSwitch = false
    private val lanNetworkMonitor by lazy {
        LanNetworkMonitor(this) {
            runOnUiThread {
                if (!isDestroyed) render()
            }
        }
    }

    private val bluetoothPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val action = pendingPermissionAction
        pendingPermissionAction = null
        if (results.values.all { it }) {
            action?.invoke()
        } else {
            val denied = results.filterValues { !it }.keys
            if (BlePermissions.permanentlyDenied(this, denied)) {
                setActionStatus(
                    "蓝牙权限已被永久拒绝：请在应用权限设置中授予「${BlePermissions.scanPermissionLabel()}」权限。",
                )
                val hint = ReadinessNavigator.launchWithFallback(
                    this,
                    ReadinessNavigator.buildBluetoothPermissionSettingsIntents(packageName),
                    "请在系统设置 → 应用 → 欧宝 中授予附近设备权限。",
                )
                if (hint != null) setActionStatus(hint)
            } else {
                setActionStatus(BlePermissions.deniedMessage("绑板或选板"))
            }
        }
    }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        setActionStatus(if (granted) "已允许通知：后台待命与停止入口可用。" else "通知被拒绝：后台保活提醒不可见。")
        render()
    }

    private val scanPairingQr = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val mac = result.data?.getStringExtra(QrScanActivity.EXTRA_MAC)
        if (result.resultCode == Activity.RESULT_OK && !mac.isNullOrBlank()) {
            startBoardBonding(mac)
        } else {
            val denied = result.data?.getStringExtra(QrScanActivity.EXTRA_REASON) ==
                QrScanActivity.REASON_NO_PERMISSION
            offerBoardCandidates(
                if (denied) "无相机权限，改为按信号强弱选择 obot 设备" else "已取消扫码，改为按信号强弱选择 obot 设备",
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_bridge_home)
        val appVersion = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }
            .getOrNull()?.trim().orEmpty()
        if (appVersion.isNotEmpty()) {
            findViewById<TextView>(R.id.tvBridgeTitle).text = "欧宝 v$appVersion"
        }
        window.statusBarColor = getColor(R.color.compare_bg)
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars =
            resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK !=
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        findViewById<View>(android.R.id.content).applyEdgeToEdgeInsets()
        StandaloneAgentHost.ensureInitialized()
        StandaloneAgentHost.refreshBundledFirmware(applicationContext)
        StandaloneAgentHost.ensureUsbWatcher(applicationContext)
        StandaloneAgentHost.ensureBluetoothWatcher(applicationContext)
        if (!bondReceiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                bondStateReceiver,
                IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED,
            )
            bondReceiverRegistered = true
        }

        val name = findViewById<EditText>(R.id.etBridgeDeviceName)
        name.setOnFocusChangeListener { _, focused ->
            if (!focused && name.text.toString() != readConfig().deviceName) saveIdentity()
        }
        name.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) name.clearFocus()
            false
        }
        findViewById<Button>(R.id.btnBridgeSaveIdentity).setOnClickListener {
            if (name.hasFocus() || name.text.toString() != readConfig().deviceName) {
                if (name.hasFocus()) name.clearFocus() else saveIdentity()
            } else {
                name.requestFocus()
                name.setSelection(0, name.text.length)
                getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                    .showSoftInput(name, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
        findViewById<TextView>(R.id.tvBridgeLanUrl).setOnClickListener { view ->
            val address = (view as TextView).text
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("局域网地址", address))
            val feedback = findViewById<TextView>(R.id.tvBridgeCopyFeedback)
            feedback.text = " ✓"
            feedback.announceForAccessibility("已复制局域网地址")
            feedback.removeCallbacks(clearCopyFeedback)
            feedback.postDelayed(clearCopyFeedback, 1500)
        }
        findViewById<Button>(R.id.btnBridgeConnect).setOnClickListener { connectBoundBoard() }
        findViewById<Button>(R.id.btnBridgeDisconnect).setOnClickListener {
            pendingBondAddress = null
            StandaloneAgentHost.disconnectPeripheral(applicationContext)
            setActionStatus("外设已断开。")
            render()
        }
        findViewById<Button>(R.id.btnBridgeUnpair).setOnClickListener { confirmUnpairBoard() }
        findViewById<Button>(R.id.btnBridgeAccessibilityAction).setOnClickListener { fixAccessibility() }
        findViewById<Button>(R.id.btnBridgeBatteryAction).setOnClickListener { requestBatteryWhitelist() }
        findViewById<Button>(R.id.btnBridgeNotificationAction).setOnClickListener { requestNotificationPermission() }
        findViewById<Button>(R.id.btnBridgeBluetoothPermissionAction).setOnClickListener {
            withBluetoothPermission(BlePermissions.bonding()) { render() }
        }
        findViewById<Button>(R.id.btnBridgeBluetoothSwitchAction).setOnClickListener {
            ReadinessNavigator.launchWithFallback(
                this,
                ReadinessNavigator.buildBluetoothSettingsIntents(packageName),
                "无法直达蓝牙设置，已打开系统设置，请开启蓝牙后返回。",
            )
        }
        findViewById<Button>(R.id.btnBridgeLocationServiceAction).setOnClickListener {
            ReadinessNavigator.launchWithFallback(
                this,
                ReadinessNavigator.buildLocationSettingsIntents(packageName),
                "无法直达定位设置，已打开应用或系统设置，请开启系统定位服务后返回。",
            )
        }
        findViewById<Button>(R.id.btnBridgeLanInfo).setOnClickListener {
            showInfoDialog(
                "局域网被控",
                "开启后，手机在当前局域网开放控制接口并广播自身，同一局域网内的电脑无需口令即可访问；\n关闭后停止监听并注销广播。",
            )
        }
        findViewById<Button>(R.id.btnBridgeRiskInfo).setOnClickListener {
            showInfoDialog(
                "安全拦截",
                "开启时，密码框、支付、转账、付款、删除、来电、受保护界面与自身界面等高风险操作会自动停手，交你本人处理。\n关闭后软件层不再拦截，外部智能体可以执行上述操作。\n无论开关状态，锁屏时禁止触控始终生效。",
            )
        }
        findViewById<Button>(R.id.btnBridgeScanBoard).setOnClickListener { launchPairingQrScan() }
        findViewById<Button>(R.id.btnBridgePickBoard).setOnClickListener { offerBoardCandidates() }
        findViewById<Button>(R.id.btnBridgeFirmwareUpgrade).setOnClickListener { upgradeBundledFirmware() }
        findViewById<SwitchMaterial>(R.id.swBridgeComputerControl).setOnCheckedChangeListener { _, checked ->
            if (!syncingControlSwitch) applyComputerControl(checked)
        }
        findViewById<SwitchMaterial>(R.id.swBridgeRiskGuard).setOnCheckedChangeListener { _, checked ->
            if (!syncingRiskSwitch) onRiskGuardToggled(checked)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // 外部授权变化不一定伴随蓝牙广播。只在面板可见时核对前置条件，变化才重绘。
                launch {
                    while (isActive) {
                        delay(1_000)
                        if (bluetoothConditions() != displayedConditions) render()
                    }
                }
                launch { ObotAccessibilityService.state.collect { render() } }
                launch { StandaloneAgentHost.peripheralState.collect { render() } }
                launch { StandaloneAgentHost.otaState.collect { render() } }
                launch { OpenApiServiceHost.lanEndpointVersion.collect { render() } }
                launch { OpenApiServiceHost.listenerRunning.collect { render() } }
            }
        }
        render()
    }

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN && currentFocus?.id == R.id.etBridgeDeviceName) {
            val name = findViewById<EditText>(R.id.etBridgeDeviceName)
            val bounds = android.graphics.Rect()
            (name.parent as View).getGlobalVisibleRect(bounds)
            if (!bounds.contains(event.rawX.toInt(), event.rawY.toInt())) {
                name.clearFocus()
                getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                    .hideSoftInputFromWindow(name.windowToken, 0)
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onStart() {
        super.onStart()
        com.obot.app.service.EdgeCapsuleOverlayController.setMainActivityVisible(true, this)
        lanNetworkMonitor.start()
    }

    override fun onStop() {
        com.obot.app.service.EdgeCapsuleOverlayController.setMainActivityVisible(false, this)
        lanNetworkMonitor.stop()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        StandaloneAgentHost.ensureBluetoothWatcher(applicationContext)
        var connectingFromPendingBond = false
        pendingBondAddress?.let { address ->
            if (runCatching { AndroidBluetoothBonder().isBonded(address) }.getOrDefault(false)) {
                pendingBondAddress = null
                connectingFromPendingBond = true
                connectBoard(address)
            }
        }
        if (!connectingFromPendingBond && pendingBondAddress == null) {
            StandaloneAgentHost.triggerAutoReconnectIfEligible(
                context = applicationContext,
                reason = "bridge_home_resume",
            )
        }
        if (StandaloneAgentHost.peripheralState.value.connected) {
            StandaloneAgentHost.refreshPeripheralRssi()
        }
        render()
    }

    override fun onDestroy() {
        if (bondReceiverRegistered) {
            runCatching { unregisterReceiver(bondStateReceiver) }
            bondReceiverRegistered = false
        }
        boardSheet?.dismiss()
        boardScanner.stop()
        super.onDestroy()
    }

    private val clearCopyFeedback = Runnable { findViewById<TextView>(R.id.tvBridgeCopyFeedback).text = "" }

    private fun readConfig(): AgentConfig = runCatching { store.deviceConfig() }.getOrDefault(AgentConfig())

    private fun render() {
        val config = readConfig()
        val snapshot = accessibilitySnapshotProvider(this)
        val name = findViewById<EditText>(R.id.etBridgeDeviceName)
        if (!name.hasFocus()) name.setText(config.deviceName)
        findViewById<TextView>(R.id.tvBridgeLanUrl).text = OpenApiEndpoints.display(config.apiPort)
        val control = findViewById<SwitchMaterial>(R.id.swBridgeComputerControl)
        if (control.isChecked != config.apiEnabled) {
            syncingControlSwitch = true
            control.isChecked = config.apiEnabled
            syncingControlSwitch = false
        }
        val riskSwitch = findViewById<SwitchMaterial>(R.id.swBridgeRiskGuard)
        if (riskSwitch.isChecked != config.riskGuardEnabled) {
            syncingRiskSwitch = true
            riskSwitch.isChecked = config.riskGuardEnabled
            syncingRiskSwitch = false
        }

        renderReadiness(config, snapshot)
    }

    private data class BluetoothConditions(
        val enabled: Boolean,
        val missingPermissions: List<String>,
        val locationEnabled: Boolean,
    )

    private var displayedConditions: BluetoothConditions? = null

    private fun bluetoothConditions() = BluetoothConditions(
        enabled = runCatching {
            getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
        }.getOrDefault(false),
        missingPermissions = BlePermissions.missing(this, BlePermissions.bonding()),
        locationEnabled = locationServicesEnabledProvider(this),
    )

    private fun renderReadiness(config: AgentConfig, snapshot: AccessibilitySnapshot) {
        val component = AccessibilitySelfHeal.componentName(this)
        val decision = selfHealDecision(snapshot, component)
        val recovery = AccessibilityRecoveryUi.describe(snapshot, component, decision)

        val power = getSystemService(PowerManager::class.java)
        val ignoringBattery = runCatching {
            power?.isIgnoringBatteryOptimizations(packageName) == true
        }.getOrDefault(false)
        val notifications = runCatching { SharingNotification(this).isEnabled() }.getOrDefault(false)
        val peripheral = StandaloneAgentHost.peripheralState.value
        val conditions = bluetoothConditions()
        displayedConditions = conditions
        val (bluetoothEnabled, missingBluetoothPermissions, locationServicesEnabled) = conditions
        val preflight = bluetoothPreflightState(
            connected = peripheral.connected,
            bluetoothEnabled = bluetoothEnabled,
            missingPermissions = missingBluetoothPermissions,
            locationServicesEnabled = locationServicesEnabled,
        )

        // 顶部警告卡只报必需缺失清单（必须权限行 + 蓝牙前置阻断），全齐整卡消失。
        val missingLabels = buildList {
            if (!snapshot.serviceBound) add("无障碍模式权限")
            if (!ignoringBattery) add("忽略电池优化")
            if (!notifications) add("后台通知")
            if (missingBluetoothPermissions.isNotEmpty()) add("附近设备")
            if (!peripheral.connected && !bluetoothEnabled) add("蓝牙未开启")
            if (!peripheral.connected && !locationServicesEnabled) add("定位服务未开启")
        }
        findViewById<View>(R.id.cardBridgeAccessibilityBlocker).apply {
            visibility = if (missingLabels.isEmpty()) View.GONE else View.VISIBLE
        }
        findViewById<TextView>(R.id.tvBridgeAccessibilityBlockerTitle).text =
            "必需权限缺失：" + missingLabels.joinToString("、")

        val accessibilityAction = findViewById<Button>(R.id.btnBridgeAccessibilityAction)
        accessibilityAction.text = recovery.actionText
        accessibilityAction.isEnabled = !snapshot.serviceBound
        findViewById<Button>(R.id.btnBridgeBatteryAction).apply {
            text = "去设置"
            isEnabled = !ignoringBattery
        }
        findViewById<Button>(R.id.btnBridgeNotificationAction).apply {
            text = "去授权"
            isEnabled = !notifications
        }

        val ready = snapshot.serviceBound && ignoringBattery && notifications && peripheral.connected &&
            (peripheral.hidReady || isUsbLink(peripheral))
        findViewById<View>(R.id.vBridgeReadyDot).backgroundTintList = ColorStateList.valueOf(
            getColor(if (ready) R.color.brand_primary else R.color.danger_accent),
        )
        renderMustRows(
            accessibilityGranted = snapshot.serviceBound,
            batteryGranted = ignoringBattery,
            notificationGranted = notifications,
            bluetoothPermissionMissing = missingBluetoothPermissions.isNotEmpty(),
            bluetoothEnabled = bluetoothEnabled,
            locationServicesEnabled = locationServicesEnabled,
            peripheralConnected = peripheral.connected,
        )

        val discovery = BleDeviceDiscovery(this)
        val bondedDevices = runCatching { discovery.bondedCandidates() }.getOrDefault(emptyList())
        val activeBondedAddrs = bondedDevices.mapNotNull { runCatching { it.address }.getOrNull()?.uppercase() }.toSet()
        recentlyRemovedBondAddresses.retainAll(activeBondedAddrs)
        val cardModel = resolvePeripheralCardModel(
            snapshot = peripheral,
            preflight = preflight,
            bondedDevices = bondedDevices,
            bundledManifests = StandaloneAgentHost.otaState.value.bundledManifests,
            lastRememberedAddress = runCatching { discovery.lastAddress() }.getOrNull(),
            ignoredRemovedAddresses = recentlyRemovedBondAddresses,
        )
        lastCardModel = cardModel
        bindPeripheralCardViews(this, cardModel, unpairInFlight = unpairInFlight)

        PermissionCenterUi.buildRows(this, findViewById(R.id.llBridgePermissions), compact = true, minimalMode = true)
    }

    /** 必须权限区：只显示未授予/未就绪行，红色强调；全部齐备整卡（含标题）隐藏。 */
    private fun renderMustRows(
        accessibilityGranted: Boolean,
        batteryGranted: Boolean,
        notificationGranted: Boolean,
        bluetoothPermissionMissing: Boolean,
        bluetoothEnabled: Boolean,
        locationServicesEnabled: Boolean,
        peripheralConnected: Boolean,
    ) {
        val rows = listOf(
            intArrayOf(R.id.rowBridgeAccessibility, R.id.ivBridgeAccessibilityIcon, R.id.btnBridgeAccessibilityAction) to !accessibilityGranted,
            intArrayOf(R.id.rowBridgeBattery, R.id.ivBridgeBatteryIcon, R.id.btnBridgeBatteryAction) to !batteryGranted,
            intArrayOf(R.id.rowBridgeNotification, R.id.ivBridgeNotificationIcon, R.id.btnBridgeNotificationAction) to !notificationGranted,
            intArrayOf(R.id.rowBridgeBluetoothPermission, R.id.ivBridgeBluetoothPermissionIcon, R.id.btnBridgeBluetoothPermissionAction) to bluetoothPermissionMissing,
            intArrayOf(R.id.rowBridgeBluetoothSwitch, R.id.ivBridgeBluetoothSwitchIcon, R.id.btnBridgeBluetoothSwitchAction) to (!peripheralConnected && !bluetoothEnabled),
            intArrayOf(R.id.rowBridgeLocationService, R.id.ivBridgeLocationServiceIcon, R.id.btnBridgeLocationServiceAction) to (!peripheralConnected && !locationServicesEnabled),
        )
        var anyVisible = false
        for ((ids, missing) in rows) {
            findViewById<View>(ids[0]).visibility = if (missing) View.VISIBLE else View.GONE
            if (!missing) continue
            anyVisible = true
            val tint = getColor(R.color.danger_accent)
            findViewById<MaterialButton>(ids[2]).apply {
                setTextColor(tint)
                setIconTint(ColorStateList.valueOf(tint))
            }
            ImageViewCompat.setImageTintList(
                findViewById<ImageView>(ids[1]),
                ColorStateList.valueOf(tint),
            )
        }
        val sectionVisibility = if (anyVisible) View.VISIBLE else View.GONE
        findViewById<View>(R.id.tvBridgeMustTitle).visibility = sectionVisibility
        findViewById<View>(R.id.cardBridgeMustPermissions).visibility = sectionVisibility
    }

    private fun saveIdentity() {
        val name = findViewById<EditText>(R.id.etBridgeDeviceName).text.toString().trim()
        if (name.isEmpty()) {
            setActionStatus("设备名称不能为空。")
            return
        }
        if (name.length > AgentConfig.MAX_DEVICE_NAME_CHARS) {
            setActionStatus("设备名称不得超过 ${AgentConfig.MAX_DEVICE_NAME_CHARS} 个字符。")
            return
        }
        val updated = store.updateConfig { latest ->
            latest.withDeviceName(name)
        }
        if (updated == null) {
            setActionStatus("保存设备身份失败，请重试。")
            return
        }
        OpenApiServiceHost.refreshDiscovery(store)
        setActionStatus("已保存设备身份，mDNS 广播已刷新。")
        render()
    }

    private fun applyComputerControl(enabled: Boolean) {
        val updated = store.updateConfig { it.copy(apiEnabled = enabled) }
        if (updated == null) {
            setActionStatus("保存电脑控制开关失败，请重试。")
            render()
            return
        }
        if (enabled) {
            val running = runCatching { OpenApiServiceHost.sync(this, store) }.getOrDefault(false)
            setActionStatus(
                if (running) {
                    "已开启：${OpenApiEndpoints.display(updated.apiPort)} · 局域网内无需口令"
                } else {
                    "已保存开启状态；无障碍服务就绪后开始监听并广播。"
                },
            )
        } else {
            runCatching { OpenApiServiceHost.stop() }
            setActionStatus("已关闭：端口停止监听并注销 mDNS 广播。")
        }
        render()
    }

    /** 关闭安全拦截先确认（与全功能设置页同一语义）；开启直接生效。 */
    private fun onRiskGuardToggled(enabled: Boolean) {
        if (enabled) {
            persistRiskGuard(enabled = true)
            return
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("关闭安全拦截？")
            .setMessage(
                "关闭后软件层将不再拦截密码框、支付、转账、付款、删除、来电界面、受保护界面与自身界面操作，" +
                    "外部 Agent 可执行这些动作。设备锁定禁触控与停止仍保留为最小安全底线。确定关闭？",
            )
            .setNegativeButton("保持开启") { _, _ -> render() }
            .setPositiveButton("确认关闭") { _, _ -> persistRiskGuard(enabled = false) }
            .setOnCancelListener { render() }
            .show()
    }

    private fun persistRiskGuard(enabled: Boolean) {
        val previous = readConfig().riskGuardEnabled
        if (enabled == previous) {
            render()
            return
        }
        val updated = store.updateConfig { it.copy(riskGuardEnabled = enabled) }
        if (updated == null) {
            setActionStatus("保存安全拦截开关失败，请重试。")
            render()
            return
        }
        OpenApiServiceHost.auditRiskGuardChange(this, previous, enabled)
        setActionStatus(
            if (enabled) "安全拦截已开启。" else "安全拦截已关闭：软件层不再拦截，锁屏禁触控底线保留。",
        )
        render()
    }

    private fun fixAccessibility() {
        val snapshot = accessibilitySnapshotProvider(this)
        setActionStatus(
            AccessibilityRecoveryUi.recover(
                activity = this,
                snapshot = snapshot,
                decisionProvider = selfHealDecisionProvider,
            ),
        )
    }

    private fun requestBatteryWhitelist() {
        val direct = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName"),
        )
        val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        val launched = runCatching { startActivity(direct) }.isSuccess ||
            runCatching { startActivity(fallback) }.isSuccess
        setActionStatus(
            if (launched) "已打开电池优化设置：请允许欧宝后台待命。" else "无法打开电池优化设置，请手动在系统设置中允许。",
        )
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            ReadinessNavigator.launchWithFallback(
                this,
                ReadinessNavigator.buildNotificationSettingsIntents(packageName),
                "已打开通知设置。",
            )
            return
        }
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            setActionStatus("通知已允许。")
            render()
            return
        }
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun launchPairingQrScan() {
        withBluetoothPermission(BlePermissions.connect()) {
            setActionStatus("打开相机扫码…")
            scanPairingQr.launch(Intent(this, QrScanActivity::class.java).putExtra(QrScanActivity.EXTRA_SHEET, true))
        }
    }

    private fun offerBoardCandidates(hint: String = "正在扫描附近的 obot 设备…") {
        withBluetoothPermission(BlePermissions.bonding()) {
            showBoardCandidatesSheet(
                activity = this,
                boardScanner = boardScanner,
                hint = hint,
                previousSheet = boardSheet,
                onSheetShown = { sheet -> boardSheet = sheet },
                onSheetDismissed = { sheet ->
                    if (boardSheet === sheet) {
                        boardSheet = null
                        boardScanner.stop()
                    }
                },
                onSelectAddress = { address -> startBoardBonding(address) },
            )
        }
    }

    private fun withBluetoothPermission(
        permissions: List<String>,
        action: () -> Unit,
    ) {
        val missing = BlePermissions.missing(this, permissions)
        if (missing.isEmpty()) {
            action()
            return
        }
        pendingPermissionAction = action
        bluetoothPermissions.launch(missing.toTypedArray())
    }

    private fun startBoardBonding(address: String) {
        pendingBondAddress = PairingQrPayload.normalize(address)
        val started = runCatching {
            BoardPairingController(
                bonder = AndroidBluetoothBonder(),
                connect = { mac -> connectBoard(mac) },
            ).pair(address)
        }.getOrDefault(PairingStart.INVALID)
        if (started != PairingStart.BONDING) pendingBondAddress = null
        setActionStatus(
            when (started) {
                PairingStart.INVALID -> "无法识别设备地址：请重新扫码或选择列表中的 obot 设备。"
                PairingStart.BONDING -> "已拉起系统蓝牙配对弹窗，完成配对后自动连接。"
                PairingStart.CONNECTING -> "设备已配对，正在建立控制通道…"
            },
        )
    }

    private fun connectBoundBoard() {
        val address = lastCardModel?.boundBoard?.address?.takeIf { it.isNotBlank() }
        withBluetoothPermission(BlePermissions.connect()) {
            connectBoard(address.orEmpty(), if (address.isNullOrBlank()) "正在连接已绑外设…" else "正在连接 $address …")
        }
    }

    private fun confirmUnpairBoard() {
        if (unpairInFlight) return
        val peripheral = StandaloneAgentHost.peripheralState.value
        val targetAddress = lastCardModel?.boundBoard?.address?.takeIf { it.isNotBlank() }
            ?: peripheral.deviceAddress.takeIf { it.isNotBlank() }
        val targetBoardId = lastCardModel?.boundBoard?.boardId?.takeIf { it.isNotBlank() }
            ?: peripheral.boardId.takeIf { it.isNotBlank() }
        showUnpairBoardDialog(this, connected = peripheral.connected) {
            executeUnpairBoard(targetAddress, targetBoardId)
        }
    }

    private fun executeUnpairBoard(targetAddress: String?, targetBoardId: String?) {
        if (unpairInFlight) return
        unpairInFlight = true
        render()
        setActionStatus("正在解除绑定…")
        lifecycleScope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    boardUnpairer?.invoke(this@BridgeHomeActivity, targetAddress)
                        ?: StandaloneAgentHost.unpairBoard(this@BridgeHomeActivity, targetAddress)
                }
                if (outcome.clearedLocalBond) {
                    recentlyRemovedBondAddresses += collectRemovedBondAddresses(
                        this@BridgeHomeActivity,
                        targetAddress,
                        targetBoardId,
                    )
                }
                setActionStatus(outcome.message)
            } finally {
                unpairInFlight = false
                render()
            }
        }
    }

    private fun connectBoard(
        address: String,
        initialStatus: String = if (address.isBlank()) "正在连接已绑外设…" else "正在连接 $address …",
    ) {
        setActionStatus(initialStatus)
        lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                boardConnector(this@BridgeHomeActivity, address)
            }
            setActionStatus(
                if (snapshot.connected) "已连接：${snapshot.linkSummary}" else "连接失败：${snapshot.lastError ?: "请重试"}",
            )
            render()
        }
    }

    private fun upgradeBundledFirmware() {
        val peripheral = StandaloneAgentHost.peripheralState.value
        val comparison = evaluateFirmwareUpgrade(
            peripheral,
            StandaloneAgentHost.otaState.value.bundledManifests,
        )
        if (comparison.availability != FirmwareUpdateAvailability.UPDATE_AVAILABLE) {
            setActionStatus(comparison.message)
            return
        }
        val started = runCatching { StandaloneAgentHost.startBundledOtaUpgrade(this) }
            .getOrDefault(false)
        setActionStatus(
            if (started) "已开始内置固件蓝牙升级，请保持外设通电与蓝牙连接。" else "无法开始升级：请先通过蓝牙连接外设。",
        )
    }

    private fun selfHealDecision(snapshot: AccessibilitySnapshot, component: String): SelfHealDecision =
        selfHealDecisionProvider?.invoke(snapshot, component)
            ?: AccessibilitySelfHeal.decide(snapshot, component)

    private fun showInfoDialog(title: String, message: String) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("知道了", null)
            .show()
    }

    /** 临时结果以短暂弹窗呈现；永久性问题由头部状态灯与对应行常驻表达。 */
    private fun setActionStatus(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    companion object {
        /** JVM/Robolectric 测试接缝；生产默认读无障碍服务单例与系统安全设置。 */
        internal var secretStoreFactory: ((Context) -> SecretStore)? = null
        internal var accessibilitySnapshotProvider: (Context) -> AccessibilitySnapshot = { context ->
            AccessibilitySelfHeal.snapshot(
                context,
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                ),
            )
        }
        internal var selfHealDecisionProvider: ((AccessibilitySnapshot, String) -> SelfHealDecision)? = null

        /** JVM/Robolectric 测试接缝：定位服务开关在 API 31+ 恒真，UI 用例以此驱动未开分支。 */
        internal var locationServicesEnabledProvider: (Context) -> Boolean = { context ->
            BlePermissions.locationServicesEnabled(context)
        }
        internal var boardConnector: (Context, String) -> PeripheralStatusSnapshot = { context, address ->
            StandaloneAgentHost.connectPeripheral(context, address.takeIf { it.isNotBlank() })
        }
        internal var boardUnpairer: ((Context, String?) -> PeripheralUnpairOutcome)? = null

        internal fun clearTestOverrides() {
            secretStoreFactory = null
            accessibilitySnapshotProvider = { context ->
                AccessibilitySelfHeal.snapshot(
                    context,
                    Settings.Secure.getString(
                        context.contentResolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    ),
                )
            }
            selfHealDecisionProvider = null
            locationServicesEnabledProvider = { context ->
                BlePermissions.locationServicesEnabled(context)
            }
            boardConnector = { context, address ->
                StandaloneAgentHost.connectPeripheral(context, address.takeIf { it.isNotBlank() })
            }
            boardUnpairer = null
        }
    }
}
