package com.obot.app.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.obot.app.R
import com.obot.app.agent.AgentBackup
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.AgentScopeMode
import com.obot.app.agent.AndroidKeystoreSecretStore
import com.obot.app.agent.ExecutionLimitMode
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.PeripheralStatusSnapshot
import com.obot.app.agent.RuntimeLogStore
import com.obot.app.agent.SecretStore
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.agent.VlmMultimodalProbe
import com.obot.app.agent.VlmMultimodalTester
import com.obot.app.agent.VlmProbeOutcome
import com.obot.app.agent.VlmProfile
import com.obot.app.agent.VlmTemplate
import com.obot.app.bridge.BleDeviceDiscovery
import com.obot.app.bridge.BundledFirmwareComparator
import com.obot.app.bridge.FirmwareUpdateAvailability
import com.obot.app.bridge.HidMode
import com.obot.app.api.LanDiscoveryTxt
import com.obot.app.api.LanNetworkMonitor
import com.obot.app.api.OpenApiEndpoints
import com.obot.app.api.OpenApiServiceHost
import com.obot.app.executor.BlePointerPolicy
import com.obot.app.executor.BlePointerPreferenceStore
import com.obot.app.executor.SharedPrefsBlePointerPreferenceStore
import com.obot.app.service.ObotAccessibilityService
import com.obot.app.voice.ApkAsrAssetProvider
import com.obot.app.voice.VoiceRoutingPolicy
import com.obot.app.service.AutoRecoveryPreferences
import com.obot.app.service.SeamlessRecoveryCoordinator
import com.obot.app.service.StandbyMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import java.util.concurrent.atomic.AtomicReference
import okio.buffer
import okio.source

internal fun bindBlePointerPolicy(
    pointerGroup: RadioGroup,
    prefs: BlePointerPreferenceStore,
    deviceKey: String,
    onChanged: (BlePointerPolicy) -> Unit = {},
) {
    var current = prefs.loadPolicy()
    pointerGroup.check(
        when (current) {
            BlePointerPolicy.AUTO -> R.id.rbBlePointerAuto
            BlePointerPolicy.FORCE_ABS -> R.id.rbBlePointerAbs
            BlePointerPolicy.FORCE_REL -> R.id.rbBlePointerRel
        }
    )
    pointerGroup.setOnCheckedChangeListener { _, checkedId ->
        val selected = when (checkedId) {
            R.id.rbBlePointerAbs -> BlePointerPolicy.FORCE_ABS
            R.id.rbBlePointerRel -> BlePointerPolicy.FORCE_REL
            else -> BlePointerPolicy.AUTO
        }
        if (selected == current) return@setOnCheckedChangeListener
        try {
            prefs.replacePolicy(selected)
        } catch (error: Exception) {
            // 保存失败保持旧值并回滚单选（t0198）：不清除探测缓存、不发变更回调。
            pointerGroup.check(
                when (current) {
                    BlePointerPolicy.AUTO -> R.id.rbBlePointerAuto
                    BlePointerPolicy.FORCE_ABS -> R.id.rbBlePointerAbs
                    BlePointerPolicy.FORCE_REL -> R.id.rbBlePointerRel
                },
            )
            android.util.Log.w("AgentSettings", "pointer_policy 保存失败: ${error.message}")
            return@setOnCheckedChangeListener
        }
        current = selected
        if (selected == BlePointerPolicy.AUTO) {
            prefs.clearDeviceProbe(deviceKey)
            prefs.clearAllDeviceProbes()
        }
        onChanged(selected)
    }
}

internal enum class SettingsSheetKind(val title: String) {
    ESP_CONN("ESP32 连接与配对"),
    POINTER_MODE("指针与触控策略"),
    VOICE_SOURCE("收音源策略"),
    OTA("固件无线升级（BLE OTA）"),
    MODEL_KEYS("模型与密钥"),
    EXECUTION_LIMIT("执行上限"),
    RUN_SCOPE("运行模式"),
    STANDBY_CHECKUP("后台待命与四项体检"),
    RUNTIME_LOG("运行日志与截图"),
    OPEN_API_SECURITY("电脑控制与风险拦截"),
    BACKUP("本机口令加密备份"),
    HARD_STOP("停止"),
}

class AgentSettingsActivity : AppCompatActivity() {
    private val store by lazy {
        val secrets = secretStoreFactory?.invoke(this) ?: AndroidKeystoreSecretStore(this)
        LocalAgentStore(this, secrets)
    }
    private val blePointerPrefs by lazy { SharedPrefsBlePointerPreferenceStore(this) { store } }

    private var currentConfig: AgentConfig = AgentConfig()
    private var storeReadable = true
    private var historyCount: Int = 0
    private var activeSheet: SettingsSheetKind? = null
    private var inWakeWordsSubpage = false
    private val asrDownloadCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
    private var ttsProbe: TtsHealthProbe? = null
    private var pendingConnectAction: (() -> Unit)? = null
    private var editingVlmProfileId: String? = null
    private var vlmFilledBaseUrl: String? = null
    private var vlmFilledModelName: String? = null
    private var vlmEditorHandledPosition: Int = -1
    private var vlmEditorGeneration = 0
    private var activeProbeJob: Job? = null
    private val activeProbeCall = AtomicReference<Call?>()
    private var runtimeLogUsedBytes: Long = 0L
    private var renderingOpenApi: Boolean = false
    private val vlmTester: VlmMultimodalTester by lazy {
        vlmTesterFactory?.invoke(this) ?: VlmMultimodalProbe()
    }

    private val exportBackup = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        uri?.let { requestBackupPassphrase(it, restore = false) }
    }
    private val restoreBackup = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { requestBackupPassphrase(it, restore = true) }
    }
    private val pickOtaFirmware = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { importOtaFirmware(it) }
    }
    private val exportRuntimeLogs = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        uri?.let { exportRuntimeLogsTo(it) }
    }
    private val bluetoothPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val action = pendingConnectAction
        pendingConnectAction = null
        if (results.values.all { it }) {
            action?.invoke()
        } else {
            val status = findViewById<TextView>(R.id.tvConfigStatus)
            val denied = results.filterValues { !it }.keys
            if (BlePermissions.permanentlyDenied(this, denied)) {
                status?.text = "蓝牙权限已被永久拒绝：请在应用权限设置中授予「${BlePermissions.scanPermissionLabel()}」权限。"
                val hint = ReadinessNavigator.launchWithFallback(
                    this,
                    ReadinessNavigator.buildBluetoothPermissionSettingsIntents(packageName),
                    "请在系统设置 → 应用 → 欧宝 中授予附近设备权限。",
                )
                if (hint != null) status?.text = hint
            } else {
                status?.text = BlePermissions.deniedMessage("连接外设")
            }
        }
    }
    private val scanPairingQr = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val mac = result.data?.getStringExtra(QrScanActivity.EXTRA_MAC)
        if (result.resultCode == android.app.Activity.RESULT_OK && !mac.isNullOrBlank()) {
            startBoardBonding(mac)
        } else {
            val denied = result.data?.getStringExtra(QrScanActivity.EXTRA_REASON) ==
                QrScanActivity.REASON_NO_PERMISSION
            offerBoardCandidates(
                if (denied) "无相机权限，改为按信号强弱选择 obot 设备" else "已取消扫码，改为按信号强弱选择 obot 设备",
            )
        }
    }

    private val bondStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            val device = bondDevice(intent) ?: return
            val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
            if (state != BluetoothDevice.BOND_BONDED) return
            val address = runCatching { device.address }.getOrNull().orEmpty()
            // 只接受本次扫码/选板请求的目标板：其他蓝牙设备配对成功不得把控制通道连到错板。
            val expected = pendingBondAddress
            if (expected != null && !address.equals(expected, ignoreCase = true)) return
            if (!BoardCandidates.isCandidate(runCatching { device.name }.getOrNull())) return
            pendingBondAddress = null
            val status = findViewById<TextView>(R.id.tvComputerControlStatus)
            status.text = "配对成功，正在建立控制通道…"
            connectBoard(address)
        }
    }
    private var bondReceiverRegistered = false
    private var pendingBondAddress: String? = null
    private val lanNetworkMonitor by lazy {
        LanNetworkMonitor(this) {
            runOnUiThread {
                if (!isDestroyed) refreshLanUiOnNetworkChange()
            }
        }
    }

    private fun refreshLanUiOnNetworkChange() {
        renderGroupedSummary()
        if (activeSheet == SettingsSheetKind.OPEN_API_SECURITY) {
            renderComputerControlSheet()
        }
    }

    /** 测试接缝：无障碍绑定态来源；生产默认同时读取服务状态与开放 API 绑定探针。 */
    internal var accessibilityBoundProvider: () -> Boolean = {
        ObotAccessibilityService.state.value.connected || OpenApiServiceHost.accessibilityBoundProbe()
    }
    private val boardScanner = BoardBleScanner(this)

    /** 蓝牙运行时授权门面：扫描与连接是两组独立权限，缺任一组都会得到空列表或 SecurityException。 */
    private fun withBluetoothPermissions(permissions: List<String>, action: () -> Unit) {
        val missing = BlePermissions.missing(this, permissions)
        if (missing.isEmpty()) {
            action()
            return
        }
        pendingConnectAction = action
        bluetoothPermissions.launch(missing.toTypedArray())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemePreferences.configStoreProvider = { ctx ->
            LocalAgentStore(ctx.applicationContext, secretStoreFactory?.invoke(ctx) ?: AndroidKeystoreSecretStore(ctx))
        }
        val activeTheme = ThemePreferences.applySaved(this)
        super.onCreate(savedInstanceState)
        StandaloneAgentHost.ensureInitialized()
        StandaloneAgentHost.refreshBundledFirmware(applicationContext)
        setContentView(R.layout.activity_agent_settings)
        findViewById<View>(android.R.id.content).applyEdgeToEdgeInsets()

        ttsProbe = (MainActivity.ttsProbeFactory ?: { ctx, cb -> AndroidTtsHealthProbe(ctx, cb) })(
            this
        ) { renderGroupedSummary() }

        val focusSection = intent.getStringExtra(EXTRA_FOCUS_SECTION)

        val btnBack = findViewById<ImageButton>(R.id.btnSettingsBack)
        val btnWakeBack = findViewById<ImageButton>(R.id.btnWakeWordsBack)
        val tvAsrModelStatus = findViewById<TextView>(R.id.tvAsrModelStatus)
        val btnDownloadAsrModel = findViewById<Button>(R.id.btnDownloadAsrModel)
        btnDownloadAsrModel.setOnClickListener {
            val provider = ApkAsrAssetProvider(applicationContext)
            btnDownloadAsrModel.isEnabled = false
            asrDownloadCancelled.set(false)
            lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        provider.downloadModel(
                            onProgress = { percent ->
                                lifecycleScope.launch {
                                    tvAsrModelStatus.text = if (percent >= 0) {
                                        "离线语音识别模型下载中：$percent%"
                                    } else {
                                        "离线语音识别模型下载中…"
                                    }
                                }
                            },
                            isCancelled = { asrDownloadCancelled.get() },
                        )
                    }
                    refreshAsrModelStatus(tvAsrModelStatus, btnDownloadAsrModel, provider)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    tvAsrModelStatus.text = "离线语音模型下载失败：${error.message ?: error.javaClass.simpleName}"
                    btnDownloadAsrModel.isEnabled = true
                }
            }
        }
        val btnThemeSystem = findViewById<TextView>(R.id.btnThemeSystem)
        val btnThemeLight = findViewById<TextView>(R.id.btnThemeLight)
        val btnThemeDark = findViewById<TextView>(R.id.btnThemeDark)
        val backdrop = findViewById<FrameLayout>(R.id.flSheetBackdrop)
        val btnCloseSheet = findViewById<Button>(R.id.btnCloseSheet)

        val vlmBase = findViewById<EditText>(R.id.etVlmBase)
        val maxSteps = findViewById<EditText>(R.id.etMaxSteps)
        val captureShortSide = findViewById<EditText>(R.id.etCaptureShortSide)
        val limitModeGroup = findViewById<RadioGroup>(R.id.rgExecutionLimitMode)
        val limitMaxSteps = findViewById<EditText>(R.id.etLimitMaxSteps)
        val limitMaxMinutes = findViewById<EditText>(R.id.etLimitMaxMinutes)
        val saveLimitButton = findViewById<Button>(R.id.btnSaveExecutionLimit)
        val peripheralStatus = findViewById<TextView>(R.id.tvPeripheralStatus)
        val wakeSpinner = findViewById<Spinner>(R.id.spinnerWakeWord)
        val applyWakeButton = findViewById<Button>(R.id.btnApplyWakeWord)
        val unpairButton = findViewById<Button>(R.id.btnUnpairPeripheral)
        val otaFirmwareInfo = findViewById<TextView>(R.id.tvOtaFirmwareInfo)
        val otaUpgradeBanner = findViewById<TextView>(R.id.tvOtaUpgradeBanner)
        val otaPackageStatus = findViewById<TextView>(R.id.tvOtaPackageStatus)
        val oneClickOtaBtn = findViewById<Button>(R.id.btnOneClickOta)
        val selectOtaBtn = findViewById<Button>(R.id.btnSelectOtaFirmware)
        val startOtaBtn = findViewById<Button>(R.id.btnStartOta)
        val abortOtaBtn = findViewById<Button>(R.id.btnAbortOta)
        val otaProgressBar = findViewById<ProgressBar>(R.id.pbOtaProgress)
        val otaProgressText = findViewById<TextView>(R.id.tvOtaProgress)
        val pointerGroup = findViewById<RadioGroup>(R.id.rgBlePointerPolicy)
        val scopeGroup = findViewById<RadioGroup>(R.id.rgScopeMode)
        val announceStepsCheck = findViewById<CheckBox>(R.id.cbAnnounceSteps)
        val status = findViewById<TextView>(R.id.tvConfigStatus)
        val saveButton = findViewById<Button>(R.id.btnSaveConfig)
        val vlmTemplate = findViewById<Spinner>(R.id.spinnerVlmTemplate)
        val testVlmButton = findViewById<Button>(R.id.btnTestVlm)
        val saveVlmButton = findViewById<Button>(R.id.btnSaveVlmProfile)
        val deleteVlmButton = findViewById<Button>(R.id.btnDeleteVlmProfile)
        val addVlmButton = findViewById<Button>(R.id.btnAddVlmProfile)

        vlmTemplate.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            VlmTemplate.entries.map { it.label },
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        vlmTemplate.setSelection(0)

        SettingsUiBuilder.bindThemeSegment(this, activeTheme, btnThemeSystem, btnThemeLight, btnThemeDark)
        val onPickTheme: (ThemeMode) -> Unit = { chosen ->
            try {
                ThemePreferences.replaceAndApply(this, chosen)
                SettingsUiBuilder.bindThemeSegment(this, chosen, btnThemeSystem, btnThemeLight, btnThemeDark)
            } catch (error: Exception) {
                android.util.Log.w("AgentSettings", "theme_mode 保存失败: ${error.message}")
                SettingsUiBuilder.bindThemeSegment(
                    this,
                    ThemePreferences.load(this),
                    btnThemeSystem,
                    btnThemeLight,
                    btnThemeDark,
                )
                android.widget.Toast.makeText(this, "保存主题失败，请重试", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        btnThemeSystem.setOnClickListener { onPickTheme(ThemeMode.SYSTEM) }
        btnThemeLight.setOnClickListener { onPickTheme(ThemeMode.LIGHT) }
        btnThemeDark.setOnClickListener { onPickTheme(ThemeMode.DARK) }

        btnBack.setOnClickListener { finish() }
        btnWakeBack.setOnClickListener { closeWakeWordsSubpage() }
        backdrop.setOnClickListener { closeSheet() }
        btnCloseSheet.setOnClickListener { closeSheet() }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        activeSheet != null -> closeSheet()
                        inWakeWordsSubpage -> closeWakeWordsSubpage()
                        else -> {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                        }
                    }
                }
            }
        )

        val snapshotResult = runCatching { store.loadSnapshot() }
        if (snapshotResult.isFailure) {
            storeReadable = false
            saveButton.isEnabled = false
            currentConfig = AgentConfig()
            historyCount = 0
        } else {
            val snap = snapshotResult.getOrThrow()
            storeReadable = true
            currentConfig = snap.config
            historyCount = snap.records.size
        }

        renderVlmProfiles()
        bindVoiceSourceGroup()
        addVlmButton.setOnClickListener { openVlmEditor(null) }
        testVlmButton.setOnClickListener { probeEditorProfile(saveOnPass = false) }
        saveVlmButton.setOnClickListener { probeEditorProfile(saveOnPass = true) }
        deleteVlmButton.setOnClickListener { deleteEditingProfile() }
        vlmTemplate.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val template = VlmTemplate.entries.getOrNull(position) ?: return
                if (position == vlmEditorHandledPosition) return
                vlmEditorHandledPosition = position
                // 字段为空或仍等于基线（自动填充值/已知预设默认）时随预设切换覆盖；用户自填不覆盖。
                // 经 CUSTOM 中转（其默认为空）不改字段，仅当当前值本身是已知默认时才记为基线。
                val baseText = vlmBase.text.toString()
                if (template.defaultBaseUrl.isNotBlank() && (baseText.isBlank() || baseText == vlmFilledBaseUrl)) {
                    vlmBase.setText(template.defaultBaseUrl)
                    vlmFilledBaseUrl = template.defaultBaseUrl
                } else if (template.defaultBaseUrl.isBlank()) {
                    vlmFilledBaseUrl = baseText.takeIf { known ->
                        VlmTemplate.entries.any { it.defaultBaseUrl == known }
                    }
                }
                val modelField = findViewById<EditText>(R.id.etVlmModel)
                val modelText = modelField.text.toString()
                if (template.defaultModel.isNotBlank() && (modelText.isBlank() || modelText == vlmFilledModelName)) {
                    modelField.setText(template.defaultModel)
                    vlmFilledModelName = template.defaultModel
                } else if (template.defaultModel.isBlank()) {
                    vlmFilledModelName = modelText.takeIf { known ->
                        VlmTemplate.entries.any { it.defaultModel == known }
                    }
                }
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        })
        maxSteps.setText(currentConfig.maxSteps.toString())
        captureShortSide.setText(currentConfig.captureMaxShortSide.toString())
        limitMaxSteps.setText(currentConfig.maxSteps.toString())
        limitMaxMinutes.setText((currentConfig.maxDurationSec / 60).coerceAtLeast(1).toString())
        limitModeGroup.check(
            when (currentConfig.executionLimitMode) {
                ExecutionLimitMode.STEPS -> R.id.rbLimitSteps
                ExecutionLimitMode.TIME -> R.id.rbLimitTime
                ExecutionLimitMode.BOTH -> R.id.rbLimitBoth
            }
        )
        scopeGroup.check(
            when (currentConfig.scopeMode) {
                AgentScopeMode.DAILY -> R.id.rbScopeDaily
                AgentScopeMode.DEV_TEST -> R.id.rbScopeDevTest
            }
        )
        announceStepsCheck.isChecked = currentConfig.announceSteps
        val runtimeQuotaInput = findViewById<EditText>(R.id.etRuntimeLogQuotaMb)
        runtimeQuotaInput.setText(currentConfig.runtimeLogQuotaMb.toString())

        scopeGroup.setOnCheckedChangeListener { _, checkedId ->
            val selectedScope = if (checkedId == R.id.rbScopeDevTest) {
                AgentScopeMode.DEV_TEST
            } else {
                AgentScopeMode.DAILY
            }
            if (selectedScope != currentConfig.scopeMode) {
                currentConfig = currentConfig.copy(scopeMode = selectedScope)
                persistQuickPreferenceIfValid(status) { it.copy(scopeMode = selectedScope) }
                renderGroupedSummary()
            }
        }
        announceStepsCheck.setOnCheckedChangeListener { _, checked ->
            if (checked != currentConfig.announceSteps) {
                currentConfig = currentConfig.copy(announceSteps = checked)
                persistQuickPreferenceIfValid(status) { it.copy(announceSteps = checked) }
                renderGroupedSummary()
            }
        }

        val computerControlSwitch = findViewById<Switch>(R.id.swComputerControl)
        val riskGuardSwitch = findViewById<Switch>(R.id.swRiskGuard)
        computerControlSwitch.setOnCheckedChangeListener { _, checked ->
            if (renderingOpenApi) return@setOnCheckedChangeListener
            applyComputerControlToggle(checked)
        }
        riskGuardSwitch.setOnCheckedChangeListener { _, checked ->
            if (renderingOpenApi) return@setOnCheckedChangeListener
            applyRiskGuardToggle(checked)
        }
        val minimalModeSwitch = findViewById<Switch>(R.id.swMinimalMode)
        minimalModeSwitch.setOnCheckedChangeListener { _, checked ->
            if (renderingOpenApi) return@setOnCheckedChangeListener
            if (checked == currentConfig.minimalMode) return@setOnCheckedChangeListener
            persistMinimalModeToggle(checked)
        }
        findViewById<Button>(R.id.btnSaveApiPort).setOnClickListener { saveApiPort() }
        findViewById<Button>(R.id.btnSaveDeviceIdentity).setOnClickListener { saveDeviceIdentity() }
        findViewById<Button>(R.id.btnComputerControlFixAccessibility).setOnClickListener {
            val statusView = findViewById<TextView>(R.id.tvComputerControlStatus)
            statusView.text = AccessibilityRecoveryUi.recover(this, currentAccessibilitySnapshot())
        }
        findViewById<Button>(R.id.btnScanPairingQr).setOnClickListener { launchPairingQrScan() }
        findViewById<Button>(R.id.btnPickBoardCandidate).setOnClickListener { offerBoardCandidates() }

        val wakeWords = mutableListOf<String>()
        val wakeDisplayLabels = mutableListOf<String>()
        val wakeAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, wakeDisplayLabels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        wakeSpinner.adapter = wakeAdapter

        fun renderPeripheralAndWake() {
            val snap = StandaloneAgentHost.peripheralState.value
            val desired = snap.activeWakeWord.takeIf { snap.connected }.orEmpty()
            peripheralStatus.text = buildString {
                append(snap.linkSummary)
                val boardForDisplay = snap.boardId.ifBlank {
                    runCatching {
                        com.obot.app.agent.resolveBondedBoardId(
                            snap,
                            com.obot.app.bridge.BleDeviceDiscovery(this@AgentSettingsActivity)
                                .bondedCandidates(),
                        )
                    }.getOrDefault("")
                }
                if (boardForDisplay.isNotBlank()) {
                    append(" ｜ 板号 $boardForDisplay")
                }
                when {
                    snap.blePaired == true -> append(" ｜ 主人已绑定")
                    snap.blePaired == false && snap.pairingWindowOpen == true ->
                        append(" ｜ 配对窗开放中")
                    snap.blePaired == false && snap.pairingWindowOpen == false ->
                        append(" ｜ 未绑定且配对窗已关闭")
                }
                if (snap.connected && !snap.hidReady) {
                    append(" ｜ 系统蓝牙输入未就绪（请开启蓝牙输入设备或重连）")
                }
                when {
                    !snap.connected -> Unit
                    snap.wakeCatalogError != null -> append(" ｜ ").append(snap.wakeCatalogError)
                    desired.isNotBlank() -> append(" ｜ 当前唤醒词：").append(WakeWordLabels.displayName(desired))
                    snap.wakeWords.isEmpty() -> append(" ｜ 板载无可用唤醒词")
                }
            }
            if (wakeWords != snap.wakeWords) {
                wakeWords.clear()
                wakeWords.addAll(snap.wakeWords)
                wakeDisplayLabels.clear()
                wakeDisplayLabels.addAll(snap.wakeWords.map(WakeWordLabels::displayName))
                wakeAdapter.notifyDataSetChanged()
            }
            val selectedIndex = wakeWords.indexOf(desired).takeIf { it >= 0 } ?: 0
            if (wakeWords.isNotEmpty() && wakeSpinner.selectedItemPosition != selectedIndex) {
                wakeSpinner.setSelection(selectedIndex)
            }
            applyWakeButton.isEnabled = snap.connected && wakeWords.isNotEmpty()
            unpairButton.isEnabled = snap.connected
            otaFirmwareInfo.text = when {
                !snap.connected -> "当前固件：未连接外设"
                snap.fwVersion.isBlank() -> "当前固件：未知（外设未回报 OTA 信息）"
                else -> buildString {
                    append("当前固件：v").append(snap.fwVersion)
                    if (snap.otaSlot.isNotBlank()) append(" ｜ 分区 ").append(snap.otaSlot)
                    if (snap.otaState.isNotBlank()) append(" ｜ ").append(snap.otaState)
                    if (snap.otaRollbackDetected) {
                        append(" ｜ 已自动回滚（失败槽位：").append(snap.otaLastInvalidSlot ?: "未知").append("）")
                    }
                }
            }
            findViewById<TextView>(R.id.tvWakeWordsCount).text = "${snap.wakeWords.size} 个"
            SettingsUiBuilder.renderWakeWordsPage(
                context = this,
                listGroup = findViewById(R.id.llWakeWordsListGroup),
                connected = snap.connected,
                words = snap.wakeWords,
                activeWord = desired,
                catalogError = snap.wakeCatalogError,
                micAbsent = snap.micState == com.obot.app.bridge.HidMicState.ABSENT,
                onSelectWord = { chosenWord -> applyBoardWakeWord(chosenWord, status, closeSubpageOnSuccess = true) },
                onOpenConnectSheet = {
                    closeWakeWordsSubpage()
                    openSheet(SettingsSheetKind.ESP_CONN)
                },
            )
            renderGroupedSummary()
        }

        fun renderOta() {
            val otaSnap = StandaloneAgentHost.otaState.value
            val peripheral = StandaloneAgentHost.peripheralState.value
            val bundledManifest = otaSnap.bundledManifests[peripheral.boardProfile]
            val comparison = BundledFirmwareComparator.compare(
                peripheral.fwVersion,
                bundledManifest,
                peripheral.boardProfile,
            )
            otaPackageStatus.text = otaSnap.selectedSummary
            otaUpgradeBanner.text = when {
                otaSnap.bundledError != null -> otaSnap.bundledError
                !peripheral.connected -> "连接外设后将按板型画像匹配内置固件"
                peripheral.boardProfile !in com.obot.app.bridge.BoardProfiles.ALL -> comparison.message
                bundledManifest == null -> "内置配套固件清单尚未生成，请重新安装完整 App"
                else -> comparison.message
            }
            otaUpgradeBanner.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (comparison.availability == FirmwareUpdateAvailability.UPDATE_AVAILABLE) {
                        R.color.amber_accent
                    } else {
                        R.color.text_primary
                    },
                )
            )
            oneClickOtaBtn.isEnabled = !otaSnap.active && peripheral.connected
            oneClickOtaBtn.text = if (comparison.availability == FirmwareUpdateAvailability.UPDATE_AVAILABLE) {
                "一键蓝牙无线升级"
            } else {
                "重新刷写内置固件"
            }
            selectOtaBtn.isEnabled = !otaSnap.active
            startOtaBtn.isEnabled = !otaSnap.active && otaSnap.selectedImage != null && peripheral.connected
            abortOtaBtn.isEnabled = otaSnap.active
            otaProgressBar.visibility = if (otaSnap.active || otaSnap.progressPercent > 0) View.VISIBLE else View.GONE
            otaProgressBar.progress = otaSnap.progressPercent
            otaProgressText.text = otaSnap.errorMessage?.let { "错误：$it" } ?: otaSnap.statusMessage
            renderGroupedSummary()
        }

        val deviceKey = SharedPrefsBlePointerPreferenceStore.currentDeviceKey(
            StandaloneAgentHost.activeTransport()?.peripheralIdentity()?.address
        )
        bindBlePointerPolicy(pointerGroup, blePointerPrefs, deviceKey) { selected ->
            status.text = "已切换鼠标指针模式：${pointerPolicyDisplayLabel(selected)}"
            renderGroupedSummary()
        }

        status.text = if (saveButton.isEnabled) {
            "设置、密钥、任务历史和偏好记忆在本机加密保存。"
        } else {
            "无法读取本机数据。可验证并恢复加密备份。"
        }

        findViewById<Button>(R.id.btnExportAgentBackup).setOnClickListener {
            exportBackup.launch("obot-agent-backup.obot")
        }
        findViewById<Button>(R.id.btnRestoreAgentBackup).setOnClickListener {
            restoreBackup.launch(arrayOf("*/*"))
        }

        fun doConnectPeripheral() {
            status.text = "正在连接外设并读取板载唤醒词…"
            lifecycleScope.launch {
                val snap = withContext(Dispatchers.IO) {
                    StandaloneAgentHost.connectPeripheral(applicationContext)
                }
                status.text = snap.lastError ?: snap.linkSummary
            }
        }

        findViewById<Button>(R.id.btnOpenSystemBluetooth).setOnClickListener {
            val hint = ReadinessNavigator.launchWithFallback(
                this,
                ReadinessNavigator.buildBluetoothSettingsIntents(packageName),
                "请在系统蓝牙设置中确认已开启 obot 设备的「输入设备」。",
            )
            if (hint != null) status.text = hint
        }

        findViewById<Button>(R.id.btnConnectPeripheral).setOnClickListener {
            withBluetoothPermissions(BlePermissions.connect(), ::doConnectPeripheral)
        }

        unpairButton.setOnClickListener {
            if (!StandaloneAgentHost.peripheralState.value.connected) {
                status.text = "外设未连接"
                return@setOnClickListener
            }
            unpairButton.isEnabled = false
            status.text = "正在解除外设绑定并重开配对窗…"
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    StandaloneAgentHost.unpairPeripheral()
                }
                val snap = StandaloneAgentHost.peripheralState.value
                status.text = if (ok) {
                    "已解除绑定，请在新手机蓝牙中配对并重新连接外设。"
                } else {
                    unpairButton.isEnabled = snap.connected
                    snap.lastError ?: "解除外设绑定失败"
                }
            }
        }

        applyWakeButton.setOnClickListener {
            val selectedWord = wakeWords.getOrNull(wakeSpinner.selectedItemPosition).orEmpty()
            applyBoardWakeWord(selectedWord, status, closeSubpageOnSuccess = false)
        }

        bindOtaControls(
            oneClickOtaBtn = oneClickOtaBtn,
            selectOtaBtn = selectOtaBtn,
            startOtaBtn = startOtaBtn,
            abortOtaBtn = abortOtaBtn,
        )

        saveButton.setOnClickListener {
            val steps = maxSteps.text.toString().toIntOrNull() ?: AgentConfig.DEFAULT_MAX_STEPS
            val shortSideText = captureShortSide.text.toString().trim()
            val shortSide = if (shortSideText.isEmpty()) {
                AgentConfig.DEFAULT_CAPTURE_SHORT_SIDE.also {
                    captureShortSide.setText(it.toString())
                }
            } else {
                shortSideText.toIntOrNull() ?: -1
            }
            val selectedScope = if (scopeGroup.checkedRadioButtonId == R.id.rbScopeDevTest) {
                AgentScopeMode.DEV_TEST
            } else {
                AgentScopeMode.DAILY
            }
            val updated = currentConfig.copy(
                scopeMode = selectedScope,
                announceSteps = announceStepsCheck.isChecked,
                maxSteps = steps,
                captureMaxShortSide = shortSide,
            )
            val error = updated.validationError()
            if (error != null) {
                status.text = error
            } else {
                saveButton.isEnabled = false
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { store.saveConfig(updated) }
                        currentConfig = updated
                        limitMaxSteps.setText(updated.maxSteps.toString())
                        status.text = "已保存到本机；重启后保持。"
                        renderGroupedSummary()
                        if (activeSheet == SettingsSheetKind.MODEL_KEYS) closeSheet()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        status.text = "保存失败；请核对本机存储后重试。"
                    } finally {
                        saveButton.isEnabled = true
                    }
                }
            }
        }

        saveLimitButton.setOnClickListener {
            val chosenMode = when (limitModeGroup.checkedRadioButtonId) {
                R.id.rbLimitTime -> ExecutionLimitMode.TIME
                R.id.rbLimitBoth -> ExecutionLimitMode.BOTH
                else -> ExecutionLimitMode.STEPS
            }
            val parsedSteps = limitMaxSteps.text.toString().trim().toIntOrNull() ?: -1
            val parsedMinutes = limitMaxMinutes.text.toString().trim().toIntOrNull() ?: -1
            val parsedDurationSec = if (parsedMinutes > 0) parsedMinutes * 60 else -1
            val updated = currentConfig.copy(
                executionLimitMode = chosenMode,
                maxSteps = parsedSteps,
                maxDurationSec = parsedDurationSec,
            )
            val err = when {
                parsedSteps !in 1..AgentConfig.MAX_STEPS_LIMIT ->
                    "步数上限需在 1..${AgentConfig.MAX_STEPS_LIMIT}"
                parsedDurationSec !in AgentConfig.MIN_DURATION_SEC..AgentConfig.MAX_DURATION_SEC ->
                    "时间上限需在 1..${AgentConfig.MAX_DURATION_SEC / 60} 分钟"
                else -> null
            }
            if (err != null) {
                status.text = err
            } else {
                saveLimitButton.isEnabled = false
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { store.saveConfig(updated) }
                        currentConfig = updated
                        maxSteps.setText(updated.maxSteps.toString())
                        status.text = "执行上限已保存。"
                        renderGroupedSummary()
                        if (activeSheet == SettingsSheetKind.EXECUTION_LIMIT) closeSheet()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        status.text = "保存执行上限失败，请重试。"
                    } finally {
                        saveLimitButton.isEnabled = true
                    }
                }
            }
        }

        val saveRuntimeLogQuota = findViewById<Button>(R.id.btnSaveRuntimeLogQuota)
        saveRuntimeLogQuota.setOnClickListener {
            val parsed = runtimeQuotaInput.text.toString().trim().toIntOrNull() ?: -1
            if (parsed !in AgentConfig.MIN_RUNTIME_LOG_QUOTA_MB..AgentConfig.MAX_RUNTIME_LOG_QUOTA_MB) {
                status.text = "运行日志容量上限需在 " +
                    "${AgentConfig.MIN_RUNTIME_LOG_QUOTA_MB}..${AgentConfig.MAX_RUNTIME_LOG_QUOTA_MB} MB"
                return@setOnClickListener
            }
            val updated = currentConfig.copy(runtimeLogQuotaMb = parsed)
            saveRuntimeLogQuota.isEnabled = false
            lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) { store.saveConfig(updated) }
                    currentConfig = updated
                    withContext(Dispatchers.IO) {
                        StandaloneAgentHost.runtimeLogStore(this@AgentSettingsActivity, store).enforceQuota()
                    }
                    status.text = "运行日志容量上限已保存：$parsed MB"
                    refreshRuntimeLogUsage()
                    renderGroupedSummary()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    status.text = "保存运行日志容量上限失败，请重试。"
                } finally {
                    saveRuntimeLogQuota.isEnabled = true
                }
            }
        }

        findViewById<Button>(R.id.btnClearRuntimeLogs).setOnClickListener {
            confirmAndClearRuntimeLogs(status)
        }

        findViewById<Button>(R.id.btnExportRuntimeLogs).setOnClickListener {
            exportRuntimeLogs.launch("obot-runtime-logs.zip")
        }

        findViewById<Button>(R.id.btnSheetToggleStandby).setOnClickListener {
            val service = ObotAccessibilityService.instance
            if (service == null) {
                ReadinessNavigator.launchWithFallback(
                    this,
                    ReadinessNavigator.buildAccessibilitySettingsIntents(packageName),
                    "请先在系统设置（辅助功能/无障碍）中开启欧宝。",
                )
                return@setOnClickListener
            }
            if (ObotAccessibilityService.state.value.standbyMode == StandbyMode.STANDALONE) {
                AutoRecoveryPreferences.setAutoStandbyPreferred(applicationContext, false)
                StandaloneAgentHost.hardStop()
                service.stopSharing("已停止独立待命")
                status.text = "已停止后台独立待命"
            } else {
                service.startStandaloneStandby()
                status.text = if (service.canShowControls()) {
                    "已开启后台独立待命（空闲零截图）"
                } else {
                    "已开启后台独立待命（未允许通知，停止通知不可见，请在通知设置中允许）"
                }
            }
            renderStandbyCheckupSheet()
            renderGroupedSummary()
        }

        findViewById<Button>(R.id.btnBatteryUnrestricted).setOnClickListener {
            val hint = ReadinessNavigator.launchWithFallback(
                this,
                SeamlessRecoveryCoordinator.buildBatteryExemptionIntents(packageName),
                "请在系统电池设置中将欧宝设为「无限制」，并在多任务界面锁定卡片。",
            )
            if (hint != null) status.text = hint
        }

        findViewById<Button>(R.id.btnHardStop).setOnClickListener {
            val elapsed = StandaloneAgentHost.hardStop()
            status.text = "已停止并释放外设（${elapsed}ms）。"
        }

        renderPeripheralAndWake()
        renderOta()
        refreshRuntimeLogUsage()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    StandaloneAgentHost.peripheralState.collect {
                        renderPeripheralAndWake()
                        renderOta()
                    }
                }
                launch {
                    StandaloneAgentHost.otaState.collect { renderOta() }
                }
                launch {
                    ObotAccessibilityService.state.collect {
                        renderGroupedSummary()
                        if (activeSheet == SettingsSheetKind.STANDBY_CHECKUP) renderStandbyCheckupSheet()
                        if (activeSheet == SettingsSheetKind.OPEN_API_SECURITY) renderComputerControlSheet()
                    }
                }
                launch {
                    StandaloneAgentHost.recordVersion.collect {
                        if (storeReadable) {
                            historyCount = runCatching { store.loadRecords().size }.getOrDefault(historyCount)
                        }
                        renderGroupedSummary()
                    }
                }
                launch {
                    OpenApiServiceHost.lanEndpointVersion.collect {
                        refreshLanUiOnNetworkChange()
                    }
                }
                launch {
                    OpenApiServiceHost.listenerRunning.collect {
                        if (activeSheet == SettingsSheetKind.OPEN_API_SECURITY) renderComputerControlSheet()
                    }
                }
            }
        }

        routeInitialFocusSection(focusSection, vlmBase)
    }

    override fun onStart() {
        super.onStart()
        lanNetworkMonitor.start()
    }

    override fun onStop() {
        lanNetworkMonitor.stop()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (storeReadable) {
            historyCount = runCatching { store.loadRecords().size }.getOrDefault(historyCount)
        }
        renderGroupedSummary()
        if (activeSheet == SettingsSheetKind.STANDBY_CHECKUP) {
            renderStandbyCheckupSheet()
        }
        if (activeSheet == SettingsSheetKind.OPEN_API_SECURITY) {
            renderComputerControlSheet()
        }
        refreshRuntimeLogUsage()
        if (!bondReceiverRegistered) {
            runCatching {
                ContextCompat.registerReceiver(
                    this,
                    bondStateReceiver,
                    IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                bondReceiverRegistered = true
            }
        }
    }

    override fun onDestroy() {
        asrDownloadCancelled.set(true)
        if (bondReceiverRegistered) {
            runCatching { unregisterReceiver(bondStateReceiver) }
            bondReceiverRegistered = false
        }
        boardScanner.stop()
        ttsProbe?.shutdown()
        ttsProbe = null
        super.onDestroy()
    }

    private fun applyBoardWakeWord(
        selectedWord: String,
        status: TextView,
        closeSubpageOnSuccess: Boolean,
    ) {
        if (!StandaloneAgentHost.peripheralState.value.connected) {
            status.text = "外设未连接"
            return
        }
        if (selectedWord.isBlank()) {
            status.text = "暂无可切换唤醒词"
            return
        }
        val label = WakeWordLabels.displayName(selectedWord)
        status.text = "正在切换板载唤醒词：$label…"
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                StandaloneAgentHost.selectWakeWord(selectedWord)
            }
            status.text = if (ok) "已切换板载唤醒词：$label" else "外设未连接或切换唤醒词失败"
            if (ok && closeSubpageOnSuccess && !isDestroyed) {
                closeWakeWordsSubpage()
            }
        }
    }

    /**
     * 快捷偏好（模式、播报）只受设置字段合法性约束，
     * 不受 VLM 配置影响：模型未配置时也不能静默丢弃偏好。
     * 非法时明确提示未保存原因。
     */
    private fun persistQuickPreferenceIfValid(
        status: TextView,
        transform: (AgentConfig) -> AgentConfig,
    ) {
        if (!storeReadable) {
            status.text = "偏好未保存：本机存储不可读。"
            return
        }
        val error = transform(currentConfig).settingsValidationError()
        if (error != null) {
            status.text = "偏好未保存：设置不合法（$error）。"
            return
        }
        lifecycleScope.launch {
            // 字段级更新在存储锁内对最新快照变换，禁止整份快照后写覆盖并发新值。
            runCatching { withContext(Dispatchers.IO) { store.updateConfig(transform) } }
                .onSuccess { status.text = "偏好已自动保存。" }
                .onFailure { status.text = "偏好未保存：保存失败，请重试。" }
        }
    }

    private fun renderComputerControlSheet() {
        val endpoint = findViewById<TextView>(R.id.tvComputerControlEndpoint)
        val readiness = findViewById<TextView>(R.id.tvComputerControlReadiness)
        val riskState = findViewById<TextView>(R.id.tvRiskGuardState)
        val switch = findViewById<Switch>(R.id.swComputerControl)
        val riskSwitch = findViewById<Switch>(R.id.swRiskGuard)
        val minimalSwitch = findViewById<Switch>(R.id.swMinimalMode)
        val port = findViewById<EditText>(R.id.etApiPort)
        val deviceName = findViewById<EditText>(R.id.etDeviceName)
        // 展示身份取自已落盘快照：旧快照首次打开时惰性补齐并固定，避免每次重绘都换随机短尾。
        val identity = if (storeReadable) {
            runCatching { store.deviceConfig() }.getOrDefault(currentConfig)
        } else {
            currentConfig
        }
        renderingOpenApi = true
        try {
            switch.isChecked = currentConfig.apiEnabled
            riskSwitch.isChecked = currentConfig.riskGuardEnabled
            minimalSwitch.isChecked = currentConfig.minimalMode
            if (!port.hasFocus()) port.setText(currentConfig.apiPort.toString())
            if (!deviceName.hasFocus()) deviceName.setText(identity.deviceName)
            findViewById<TextView>(R.id.tvDeviceIdSmall).text = "device_id: ${identity.deviceId}"
        } finally {
            renderingOpenApi = false
        }
        val accessibilityBound = accessibilityBoundProvider()
        endpoint.text = when {
            !currentConfig.apiEnabled -> "未开启（不监听任何端口）"
            !accessibilityBound -> "已开启，等待无障碍前台服务启动监听；地址 ${OpenApiEndpoints.display(currentConfig.apiPort)}"
            OpenApiServiceHost.isRunning() -> {
                val mdns = when (OpenApiServiceHost.discoveryState()) {
                    com.obot.app.api.DiscoveryState.REGISTER_FAILED,
                    com.obot.app.api.DiscoveryState.UNREGISTER_FAILED,
                    -> "mDNS 广播异常（${OpenApiServiceHost.discoveryStateDetail() ?: "局域网发现不可用"}）"
                    else -> "mDNS 广播 ${LanDiscoveryTxt.SERVICE_TYPE}"
                }
                "监听中 · ${OpenApiEndpoints.display(currentConfig.apiPort)}\n局域网零鉴权 · $mdns"
            }
            else -> "已开启，等待无障碍前台服务启动监听；地址 ${OpenApiEndpoints.display(currentConfig.apiPort)}"
        }
        val blocker = ComputerControlReadiness.blocker(
            accessibilityBound = accessibilityBound,
            peripheralConnected = StandaloneAgentHost.peripheralState.value.connected,
        )
        readiness.text = when {
            !currentConfig.apiEnabled -> "电脑控制就绪判定：未开启"
            blocker == null -> "电脑控制就绪判定：就绪（无障碍与外设均在位，无需端侧模型或口令）"
            else -> "电脑控制就绪判定：待处理 · $blocker"
        }
        renderComputerControlAccessibilityGuide(accessibilityBound)
        // 只回填风险状态；操作结果提示（tvComputerControlStatus）不得在重绘中被覆盖。
        riskState.text = if (currentConfig.riskGuardEnabled) {
            "风险拦截开启：密码框与危险操作会立即停手；下单待支付等确认环节会自然提醒本人完成。"
        } else {
            "风险拦截已关闭：软件层不再拦截；锁屏禁触控与停止仍是安全底线。"
        }
    }

    private fun currentAccessibilitySnapshot(): com.obot.app.service.AccessibilitySnapshot {
        val enabled = android.provider.Settings.Secure.getString(
            contentResolver,
            android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        )
        return com.obot.app.service.AccessibilitySelfHeal.snapshot(this, enabled)
            .copy(serviceBound = accessibilityBoundProvider())
    }

    private fun renderComputerControlAccessibilityGuide(accessibilityBound: Boolean) {
        val guideBox = findViewById<View>(R.id.llComputerControlA11yGuide)
        if (accessibilityBound) {
            guideBox.visibility = View.GONE
            return
        }
        val snapshot = currentAccessibilitySnapshot()
        val component = com.obot.app.service.AccessibilitySelfHeal.componentName(this)
        val recovery = AccessibilityRecoveryUi.describe(snapshot, component)
        val guideText = findViewById<TextView>(R.id.tvComputerControlA11yGuide)
        val fixBtn = findViewById<Button>(R.id.btnComputerControlFixAccessibility)
        guideBox.visibility = View.VISIBLE
        if (currentConfig.apiEnabled) {
            guideBox.setBackgroundColor(getColor(R.color.status_error_bg))
            guideText.setTextColor(getColor(R.color.status_error_fg))
            guideText.text = "电脑控制已开启，但无障碍服务未运行：已暂停监听与广播，重开后自动恢复连接。"
        } else {
            guideBox.setBackgroundColor(getColor(R.color.alert_bg))
            guideText.setTextColor(getColor(R.color.alert_text))
            guideText.text = "无障碍看屏服务未绑定：${recovery.statusText}"
        }
        fixBtn.text = recovery.blockerActionText
    }

    internal fun applyComputerControlToggle(enabled: Boolean) {
        val status = findViewById<TextView>(R.id.tvComputerControlStatus)
        val base = runCatching { store.deviceConfig() }.getOrDefault(currentConfig)
        val next = base.copy(apiEnabled = enabled)
        if (!saveOpenApiConfig(next)) {
            status.text = "保存电脑控制开关失败，请重试。"
            renderComputerControlSheet()
            return
        }
        if (enabled) {
            val running = OpenApiServiceHost.sync(this, store)
            status.text = if (running) {
                "已开启：${OpenApiEndpoints.display(next.apiPort)} · 局域网内无需口令"
            } else {
                "已保存开启状态；请确认无障碍服务已启用后自动开始监听并广播。"
            }
        } else {
            OpenApiServiceHost.stop()
            status.text = "已关闭，端口已停止监听并注销广播。"
        }
        renderComputerControlSheet()
        renderGroupedSummary()
    }

    private fun saveDeviceIdentity() {
        val status = findViewById<TextView>(R.id.tvComputerControlStatus)
        val name = findViewById<EditText>(R.id.etDeviceName).text.toString().trim()
        com.obot.app.agent.DeviceIdentity.mutationError(name)?.let {
            status.text = it
            return
        }
        val base = runCatching { store.deviceConfig() }.getOrDefault(currentConfig)
        if (!saveOpenApiConfig(base.withDeviceName(name))) {
            status.text = "保存设备名称失败，请重试。"
            return
        }
        OpenApiServiceHost.refreshDiscovery(store)
        status.text = "已保存设备名称，局域网广播已刷新。"
        renderComputerControlSheet()
        renderGroupedSummary()
    }

    private fun launchPairingQrScan() {
        withBluetoothPermissions(BlePermissions.connect()) {
            val status = findViewById<TextView>(R.id.tvComputerControlStatus)
            status.text = "打开相机扫码…"
            scanPairingQr.launch(Intent(this, QrScanActivity::class.java))
        }
    }

    /** 扫码不可用（取消/无相机权限）时的尾号选板：短扫 `obot-*` 并按 RSSI 由强到弱列出。 */
    @SuppressLint("MissingPermission")
    internal fun bondedBoardCandidates(): List<BoardCandidate> = runCatching {
        BoardCandidates.bondedCandidates(
            BleDeviceDiscovery(this).bondedCandidates().map { device -> device.name to device.address },
        )
    }.getOrDefault(emptyList())

    internal fun offerBoardCandidates(hint: String = "正在扫描附近的 obot 设备…") {
        withBluetoothPermissions(BlePermissions.bonding()) {
            val status = findViewById<TextView>(R.id.tvComputerControlStatus)
            status.text = hint
            boardScanner.scan(
                onFailure = { failure -> if (!isDestroyed) status.text = failure.userMessage() },
            ) { candidates ->
                if (isDestroyed) return@scan
                val merged = BoardCandidates.merge(candidates, bondedBoardCandidates())
                if (merged.isEmpty()) {
                    status.text = "未发现 obot 设备：请让设备通电等待配对后重试。"
                    return@scan
                }
                val density = resources.displayMetrics.density
                fun dp(value: Int) = (value * density).toInt()
                val sheet = BottomSheetDialog(this, R.style.Theme_Obot_BottomSheet)
                val list = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(20), dp(20), dp(20), dp(20))
                }
                list.addView(TextView(this).apply {
                    text = "蓝牙设备"
                    textSize = 20f
                    setTextColor(ContextCompat.getColor(this@AgentSettingsActivity, R.color.text_primary))
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                })
                list.addView(TextView(this).apply {
                    text = "选择要配对的设备"
                    textSize = 13f
                    setTextColor(ContextCompat.getColor(this@AgentSettingsActivity, R.color.text_secondary))
                    setPadding(0, dp(4), 0, 0)
                })
                merged.forEach { candidate ->
                    list.addView(styledBoardCandidateButton(this, candidate) {
                        sheet.dismiss()
                        startBoardBonding(candidate.address)
                    })
                }
                sheet.setContentView(ScrollView(this).apply { addView(list) })
                sheet.show()
            }
        }
    }

    /** 拉起系统配对弹窗；已配对则直接建连。 */
    internal fun startBoardBonding(address: String) {
        val status = findViewById<TextView>(R.id.tvComputerControlStatus)
        pendingBondAddress = PairingQrPayload.normalize(address)
        val started = BoardPairingController(
            bonder = AndroidBluetoothBonder(),
            connect = { mac -> connectBoard(mac) },
        ).pair(address)
        if (started != PairingStart.BONDING) pendingBondAddress = null
        status.text = when (started) {
            PairingStart.INVALID -> "无法识别设备地址：请重新扫码或选择列表中的 obot 设备。"
            PairingStart.BONDING -> "已拉起系统蓝牙配对弹窗，完成配对后自动连接。"
            PairingStart.CONNECTING -> "设备已配对，正在建立控制通道…"
        }
    }

    private fun connectBoard(address: String) {
        val status = findViewById<TextView>(R.id.tvComputerControlStatus)
        status.text = "正在连接 $address …"
        lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                // 显式目标 MAC：多板环境下必须连用户扫码/选中的那块板。
                StandaloneAgentHost.connectPeripheral(this@AgentSettingsActivity, address)
            }
            status.text = if (snapshot.connected) {
                "已连接 ${snapshot.linkSummary.take(40)}"
            } else {
                "连接失败：${snapshot.lastError ?: snapshot.linkSummary}"
            }
            renderComputerControlSheet()
            renderGroupedSummary()
        }
    }

    private fun bondDevice(intent: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

    internal fun applyRiskGuardToggle(enabled: Boolean) {
        if (enabled == currentConfig.riskGuardEnabled) return
        if (enabled) {
            persistRiskGuardToggle(enabled = true)
            return
        }
        val riskSwitch = findViewById<Switch>(R.id.swRiskGuard)
        AlertDialog.Builder(this)
            .setTitle("关闭风险拦截？")
            .setMessage(
                "关闭后软件层将不再拦截密码框、支付、转账、付款、删除、来电界面、受保护界面与自身界面操作，" +
                    "外部 Agent 可执行这些动作。设备锁定禁触控与停止仍保留为最小安全底线。确定关闭？",
            )
            .setNegativeButton("保持开启") { _, _ ->
                renderingOpenApi = true
                riskSwitch.isChecked = true
                renderingOpenApi = false
            }
            .setPositiveButton("确认关闭") { _, _ ->
                persistRiskGuardToggle(enabled = false)
            }
            .setOnCancelListener {
                renderingOpenApi = true
                riskSwitch.isChecked = true
                renderingOpenApi = false
            }
            .show()
    }

    /**
     * 风险拦截开关落盘：失败时明确提示并重绘回滚到已保存值（currentConfig 未变），
     * 不得静默回弹让用户误以为已切换；成功变更写入审计日志（来源 local-ui）。
     */
    private fun persistMinimalModeToggle(enabled: Boolean) {
        val status = findViewById<TextView>(R.id.tvComputerControlStatus)
        val fresh = runCatching { store.loadConfig() }.getOrDefault(currentConfig)
        if (!saveOpenApiConfig(fresh.copy(minimalMode = enabled))) {
            status.text = "保存极简模式开关失败，请重试。"
            renderComputerControlSheet()
            return
        }
        if (enabled) StandaloneAgentHost.onMinimalModeChanged(true)
        // 广播 TXT 携带 minimal_mode：本机切换后立即刷新 mDNS，避免外部发现读到旧模式。
        OpenApiServiceHost.refreshDiscovery(store)
        status.text = if (enabled) {
            "极简模式已开启：返回主页将进入极简面板，端侧任务与语音路由暂停。"
        } else {
            "全功能模式已开启。"
        }
        renderComputerControlSheet()
    }

    private fun persistRiskGuardToggle(enabled: Boolean) {
        val status = findViewById<TextView>(R.id.tvComputerControlStatus)
        val previous = currentConfig.riskGuardEnabled
        if (!saveOpenApiConfig(currentConfig.copy(riskGuardEnabled = enabled))) {
            status.text = "保存风险拦截开关失败，请重试。"
            renderComputerControlSheet()
            renderGroupedSummary()
            return
        }
        OpenApiServiceHost.auditRiskGuardChange(this, previous, enabled)
        renderComputerControlSheet()
        renderGroupedSummary()
    }

    private fun saveApiPort() {
        val status = findViewById<TextView>(R.id.tvComputerControlStatus)
        val input = findViewById<EditText>(R.id.etApiPort).text.toString().trim().toIntOrNull()
        if (input == null || input !in AgentConfig.MIN_API_PORT..AgentConfig.MAX_API_PORT) {
            status.text = "端口需在 ${AgentConfig.MIN_API_PORT}..${AgentConfig.MAX_API_PORT}"
            return
        }
        val next = currentConfig.copy(apiPort = input)
        if (!saveOpenApiConfig(next)) {
            status.text = "保存端口失败，请重试。"
            return
        }
        if (next.apiEnabled) {
            val running = OpenApiServiceHost.sync(this, store)
            status.text = if (running) "端口已保存并重新监听。" else "端口已保存；等待无障碍服务启动监听。"
        } else {
            status.text = "端口已保存。"
        }
        renderComputerControlSheet()
        renderGroupedSummary()
    }

    private fun saveOpenApiConfig(next: AgentConfig): Boolean = runCatching {
        store.saveConfig(next)
        currentConfig = next
        true
    }.getOrDefault(false)

    private fun renderGroupedSummary() {
        val peripheral = StandaloneAgentHost.peripheralState.value
        val ota = StandaloneAgentHost.otaState.value
        val serviceState = ObotAccessibilityService.state.value
        val status = findViewById<TextView>(R.id.tvConfigStatus)

        val groupGuard = findViewById<LinearLayout>(R.id.llGroupGuard)
        val groupPermissions = findViewById<LinearLayout>(R.id.llGroupPermissions)
        val groupPeripheral = findViewById<LinearLayout>(R.id.llGroupPeripheral)
        val groupModel = findViewById<LinearLayout>(R.id.llGroupModel)
        val groupDataRows = findViewById<LinearLayout>(R.id.llGroupDataRows)
        groupGuard.removeAllViews()
        groupPeripheral.removeAllViews()
        groupModel.removeAllViews()
        groupDataRows.removeAllViews()
        PermissionCenterUi.buildRows(this, groupPermissions, minimalMode = currentConfig.minimalMode)

        // 1. 运行守护分组
        val checkupInput = ReadinessCollector.collect(
            context = this,
            serviceState = serviceState,
            peripheral = peripheral,
            config = if (storeReadable) currentConfig else null,
            localDataError = if (storeReadable) null else "无法读取本机配置",
            ttsProbe = ttsProbe ?: DisabledTtsHealthProbe,
        )
        val report = ReadinessDiagnostics.evaluate(checkupInput)
        val guardFirmwareComparison = BundledFirmwareComparator.compare(
            peripheral.fwVersion,
            ota.bundledManifests[peripheral.boardProfile],
            peripheral.boardProfile,
        )
        val firmwareHint = if (guardFirmwareComparison.availability == FirmwareUpdateAvailability.UPDATE_AVAILABLE) {
            " · 固件可升级"
        } else {
            ""
        }
        val guardValue: String
        val guardValueColorRes: Int
        val guardDotColorRes: Int?
        if (!report.allReady) {
            guardValue = "${report.abnormalCount} 项待处理$firmwareHint"
            guardValueColorRes = R.color.amber_accent
            guardDotColorRes = if (serviceState.sharing) R.color.brand_emerald else R.color.amber_accent
        } else {
            val totalLights = report.lights.size
            when (serviceState.standbyMode) {
                StandbyMode.STANDALONE -> {
                    guardValue = "独立待命 · $totalLights/$totalLights 就绪$firmwareHint"
                    guardValueColorRes = R.color.esp_online_fg
                    guardDotColorRes = R.color.brand_emerald
                }
                StandbyMode.NONE -> {
                    guardValue = "未开启 · $totalLights/$totalLights 就绪$firmwareHint"
                    guardValueColorRes = R.color.text_muted
                    guardDotColorRes = null
                }
            }
        }
        SettingsUiBuilder.addChevronRow(
            context = this,
            group = groupGuard,
            tagValue = SettingsUiBuilder.TAG_ROW_STANDBY_CHECKUP,
            label = "后台待命与四项体检",
            valueText = guardValue,
            valueColorRes = guardValueColorRes,
            leadingDotColorRes = guardDotColorRes,
            onClick = { openSheet(SettingsSheetKind.STANDBY_CHECKUP) },
        )
        SettingsUiBuilder.addChevronRow(
            context = this,
            group = groupGuard,
            tagValue = SettingsUiBuilder.TAG_ROW_HARD_STOP,
            label = "停止与紧急释放",
            valueText = "立即中止并释放外设",
            valueColorRes = R.color.danger_accent,
            addBottomDivider = false,
            onClick = { openSheet(SettingsSheetKind.HARD_STOP) },
        )

        // 2. ESP32 外设分组
        val splitBrain = peripheral.connected && !peripheral.hidReady
        val connLabel = when {
            splitBrain -> "控制已连 · 输入未就绪"
            peripheral.connected && peripheral.mode == HidMode.USB_ABS -> "USB 直连"
            peripheral.connected && peripheral.mode == HidMode.BLE_ABS -> "蓝牙直触"
            peripheral.connected && peripheral.mode == HidMode.BLE_REL -> "蓝牙鼠标"
            peripheral.connected -> "已连接"
            else -> "未连接"
        } + VoiceRoutingPolicy.micBadgeLabel(peripheral.connected, peripheral.micState)
        SettingsUiBuilder.addChevronRow(
            context = this,
            group = groupPeripheral,
            tagValue = SettingsUiBuilder.TAG_ROW_ESP_CONN,
            label = "连接状态",
            valueText = connLabel,
            leadingDotColorRes = when {
                splitBrain -> R.color.amber_accent
                peripheral.connected -> R.color.brand_emerald
                else -> R.color.danger_accent
            },
            onClick = { openSheet(SettingsSheetKind.ESP_CONN) },
        )

        val wakeLabel = when {
            !peripheral.connected -> "未连接"
            peripheral.micState == com.obot.app.bridge.HidMicState.ABSENT -> "无外接麦 · 手机麦"
            !peripheral.wakeCatalogError.isNullOrBlank() -> "读取异常"
            peripheral.activeWakeWord.isNotBlank() -> WakeWordLabels.displayName(peripheral.activeWakeWord)
            else -> "${peripheral.wakeWords.size} 个"
        }
        SettingsUiBuilder.addChevronRow(
            context = this,
            group = groupPeripheral,
            tagValue = SettingsUiBuilder.TAG_ROW_WAKE_WORD,
            label = "离线唤醒词",
            valueText = wakeLabel,
            onClick = { openWakeWordsSubpage() },
        )

        val pointerVal = if (peripheral.connected && peripheral.mode == HidMode.USB_ABS) {
            "USB 直点"
        } else {
            pointerPolicyDisplayLabel(blePointerPrefs.loadPolicy())
        }
        SettingsUiBuilder.addChevronRow(
            context = this,
            group = groupPeripheral,
            tagValue = SettingsUiBuilder.TAG_ROW_POINTER_MODE,
            label = "指针与触控策略",
            valueText = pointerVal,
            onClick = { openSheet(SettingsSheetKind.POINTER_MODE) },
        )
        SettingsUiBuilder.addChevronRow(
            context = this,
            group = groupPeripheral,
            tagValue = SettingsUiBuilder.TAG_ROW_VOICE_SOURCE,
            label = "收音源策略",
            valueText = voiceSourceLabel(currentConfig.voiceSourceMode),
            onClick = { openSheet(SettingsSheetKind.VOICE_SOURCE) },
        )

        val firmwareComparison = BundledFirmwareComparator.compare(
            peripheral.fwVersion,
            ota.bundledManifests[peripheral.boardProfile],
            peripheral.boardProfile,
        )
        val otaVal = when {
            ota.active -> "升级中 ${ota.progressPercent}%"
            firmwareComparison.availability == FirmwareUpdateAvailability.UPDATE_AVAILABLE ->
                "v${peripheral.fwVersion.removePrefix("v")} → v${firmwareComparison.bundledVersion} 可升级"
            firmwareComparison.availability == FirmwareUpdateAvailability.UP_TO_DATE ->
                "v${peripheral.fwVersion} · 已最新"
            // UNKNOWN（版本为空/不可解析或内置清单不可用）不得误报已最新，呈现未知状态。
            peripheral.connected && peripheral.fwVersion.isNotBlank() -> "v${peripheral.fwVersion} · 版本未知"
            peripheral.connected -> "已连接 · 版本未知"
            else -> "未连接"
        }
        val showOtaDot = peripheral.otaRollbackDetected ||
            ota.selectedImage != null ||
            firmwareComparison.availability == FirmwareUpdateAvailability.UPDATE_AVAILABLE
        SettingsUiBuilder.addChevronRow(
            context = this,
            group = groupPeripheral,
            tagValue = SettingsUiBuilder.TAG_ROW_FIRMWARE_OTA,
            label = "固件更新",
            valueText = otaVal,
            valueColorRes = if (firmwareComparison.availability == FirmwareUpdateAvailability.UPDATE_AVAILABLE) {
                R.color.amber_accent
            } else {
                R.color.text_muted
            },
            trailingDotColorRes = if (showOtaDot) R.color.amber_accent else null,
            addBottomDivider = false,
            onClick = { openSheet(SettingsSheetKind.OTA) },
        )

        // 3. 模型与执行分组
        val activeVlm = currentConfig.activeVlmProfile()
        val (keyLabel, keyColorRes) = when {
            activeVlm == null -> "未配置 · 请添加模型" to R.color.amber_accent
            currentConfig.vlmValidationError() != null -> "配置异常" to R.color.amber_accent
            else -> "${currentConfig.vlmProfiles.size} 个模型 · 当前 ${activeVlm.displayName}" to R.color.text_muted
        }
        SettingsUiBuilder.addChevronRow(
            context = this,
            group = groupModel,
            tagValue = SettingsUiBuilder.TAG_ROW_MODEL_KEYS,
            label = "模型与密钥",
            valueText = keyLabel,
            valueColorRes = keyColorRes,
            onClick = { openSheet(SettingsSheetKind.MODEL_KEYS) },
        )

        val limitMinutes = (currentConfig.maxDurationSec / 60).coerceAtLeast(1)
        val limitSummary = when (currentConfig.executionLimitMode) {
            ExecutionLimitMode.STEPS -> "按步数 · ${currentConfig.maxSteps} 步"
            ExecutionLimitMode.TIME -> "按时间 · $limitMinutes 分钟"
            ExecutionLimitMode.BOTH -> "${currentConfig.maxSteps} 步 / $limitMinutes 分钟"
        }
        SettingsUiBuilder.addChevronRow(
            context = this,
            group = groupModel,
            tagValue = SettingsUiBuilder.TAG_ROW_EXECUTION_LIMIT,
            label = "执行上限",
            valueText = limitSummary,
            onClick = { openSheet(SettingsSheetKind.EXECUTION_LIMIT) },
        )

        SettingsUiBuilder.addSwitchRow(
            context = this,
            group = groupModel,
            tagValue = SettingsUiBuilder.TAG_ROW_STEP_TTS,
            label = "步骤语音播报",
            checked = currentConfig.announceSteps,
            onToggle = {
                val checkBox = findViewById<CheckBox>(R.id.cbAnnounceSteps)
                checkBox.isChecked = !checkBox.isChecked
            },
        )

        val scopeLabel = if (currentConfig.scopeMode == AgentScopeMode.DAILY) {
            "日常全开放"
        } else {
            "仅测试靶场"
        }
        SettingsUiBuilder.addChevronRow(
            context = this,
            group = groupModel,
            tagValue = SettingsUiBuilder.TAG_ROW_RUN_SCOPE,
            label = "运行模式",
            valueText = scopeLabel,
            onClick = { openSheet(SettingsSheetKind.RUN_SCOPE) },
        )

        val apiLabel = if (currentConfig.apiEnabled) {
            "已开启 · ${OpenApiEndpoints.display(currentConfig.apiPort)}"
        } else {
            "已关闭"
        }
        SettingsUiBuilder.addChevronRow(
            context = this,
            group = groupModel,
            tagValue = SettingsUiBuilder.TAG_ROW_OPEN_API,
            label = "电脑控制",
            valueText = apiLabel,
            valueColorRes = if (currentConfig.apiEnabled) R.color.brand_primary else R.color.text_muted,
            onClick = { openSheet(SettingsSheetKind.OPEN_API_SECURITY) },
        )
        SettingsUiBuilder.addChevronRow(
            context = this,
            group = groupModel,
            tagValue = SettingsUiBuilder.TAG_ROW_RISK_GUARD,
            label = "风险拦截",
            valueText = if (currentConfig.riskGuardEnabled) "开启（默认）" else "已关闭",
            valueColorRes = if (currentConfig.riskGuardEnabled) R.color.text_muted else R.color.danger_accent,
            addBottomDivider = false,
            onClick = { openSheet(SettingsSheetKind.OPEN_API_SECURITY) },
        )

        // 4. 外观与数据分组
        SettingsUiBuilder.addChevronRow(
            context = this,
            group = groupDataRows,
            tagValue = SettingsUiBuilder.TAG_ROW_RUNTIME_LOG,
            label = "运行日志与逐步截图",
            valueText = runtimeLogUsageLabel(),
            onClick = { openSheet(SettingsSheetKind.RUNTIME_LOG) },
        )

        val historyLabel = if (historyCount > 0) "$historyCount 条" else "暂无记录"
        SettingsUiBuilder.addChevronRow(
            context = this,
            group = groupDataRows,
            tagValue = SettingsUiBuilder.TAG_ROW_CLEAR_HISTORY,
            label = "清空对话记录",
            valueText = historyLabel,
            onClick = { confirmAndClearHistory(status) },
        )

        SettingsUiBuilder.addChevronRow(
            context = this,
            group = groupDataRows,
            tagValue = SettingsUiBuilder.TAG_ROW_BACKUP,
            label = "加密备份与恢复",
            addBottomDivider = false,
            onClick = { openSheet(SettingsSheetKind.BACKUP) },
        )

    }

    private fun renderVlmProfiles() {
        SettingsUiBuilder.renderVlmProfiles(
            context = this,
            group = findViewById(R.id.llVlmProfileList),
            profiles = currentConfig.vlmProfiles,
            activeId = currentConfig.activeVlmProfile()?.id,
            onActivate = { profile -> activateVlmProfile(profile) },
            onEdit = { profile -> openVlmEditor(profile) },
        )
    }

    private fun activateVlmProfile(profile: VlmProfile) {
        if (!storeReadable) return
        val previous = currentConfig
        val updated = previous.activateVlmProfile(profile.id)
        if (updated == previous) return
        currentConfig = updated
        renderVlmProfiles()
        renderGroupedSummary()
        findViewById<TextView>(R.id.tvConfigStatus).text = "已切换当前模型：${profile.displayName}"
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { store.saveConfig(updated) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                currentConfig = previous
                renderVlmProfiles()
                renderGroupedSummary()
                findViewById<TextView>(R.id.tvConfigStatus).text = "切换模型保存失败，已恢复原模型。"
            }
        }
    }

    private fun openVlmEditor(profile: VlmProfile?) {
        val spinner = findViewById<Spinner>(R.id.spinnerVlmTemplate)
        val base = findViewById<EditText>(R.id.etVlmBase)
        editingVlmProfileId = profile?.id
        vlmEditorGeneration++
        val initialTemplate = profile?.template ?: VlmTemplate.DEEPSEEK_OFFICIAL
        // 程序化选中当前模板位置：布局后分发的回调按已处理位置忽略，避免打开编辑器时覆写已存值。
        vlmEditorHandledPosition = VlmTemplate.entries.indexOf(initialTemplate)
        spinner.setSelection(vlmEditorHandledPosition)
        findViewById<EditText>(R.id.etVlmDisplayName).setText(profile?.displayName.orEmpty())
        base.setText(profile?.baseUrl ?: profile?.template?.defaultBaseUrl ?: VlmTemplate.DEEPSEEK_OFFICIAL.defaultBaseUrl)
        findViewById<EditText>(R.id.etVlmKey).setText(profile?.apiKey.orEmpty())
        findViewById<EditText>(R.id.etVlmModel).setText(
            profile?.model ?: initialTemplate.defaultModel,
        )
        // 基线只认已知预设默认值：已存自定义端点/模型不记基线，切换预设不覆盖。
        vlmFilledBaseUrl = base.text.toString().takeIf { known ->
            VlmTemplate.entries.any { it.defaultBaseUrl == known }
        }
        vlmFilledModelName = findViewById<EditText>(R.id.etVlmModel).text.toString().takeIf { known ->
            VlmTemplate.entries.any { it.defaultModel == known }
        }
        findViewById<TextView>(R.id.tvVlmProbeStatus).text = ""
        findViewById<Button>(R.id.btnTestVlm).isEnabled = true
        findViewById<Button>(R.id.btnSaveVlmProfile).isEnabled = true
        findViewById<View>(R.id.llVlmEditor).visibility = View.VISIBLE
        findViewById<View>(R.id.btnDeleteVlmProfile).visibility = if (profile == null) View.GONE else View.VISIBLE
    }

    private fun closeVlmEditor() {
        editingVlmProfileId = null
        vlmEditorGeneration++
        activeProbeJob?.cancel()
        activeProbeCall.get()?.cancel()
        findViewById<View>(R.id.llVlmEditor).visibility = View.GONE
        findViewById<TextView>(R.id.tvVlmProbeStatus).text = ""
    }

    private fun readEditorProfile(): VlmProfile = VlmProfile(
        id = editingVlmProfileId ?: java.util.UUID.randomUUID().toString(),
        displayName = findViewById<EditText>(R.id.etVlmDisplayName).text.toString().trim(),
        template = VlmTemplate.entries.getOrElse(
            findViewById<Spinner>(R.id.spinnerVlmTemplate).selectedItemPosition,
        ) { VlmTemplate.CUSTOM_OPENAI_COMPATIBLE },
        baseUrl = findViewById<EditText>(R.id.etVlmBase).text.toString().trim(),
        apiKey = findViewById<EditText>(R.id.etVlmKey).text.toString(),
        model = findViewById<EditText>(R.id.etVlmModel).text.toString().trim(),
    )

    private fun probeEditorProfile(saveOnPass: Boolean) {
        val profile = readEditorProfile()
        val probeStatus = findViewById<TextView>(R.id.tvVlmProbeStatus)
        profile.validationError()?.let {
            probeStatus.text = it
            return
        }
        val testButton = findViewById<Button>(R.id.btnTestVlm)
        val saveButton = findViewById<Button>(R.id.btnSaveVlmProfile)
        testButton.isEnabled = false
        saveButton.isEnabled = false
        probeStatus.text = "正在测试连接与多模态看图能力…"
        val generation = vlmEditorGeneration
        val probeCall = AtomicReference<Call?>()
        val probeCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val job = lifecycleScope.launch {
            val deferred = async(Dispatchers.IO) {
                vlmTester.probe(
                    profile,
                    { call ->
                        probeCall.set(call)
                        activeProbeCall.set(call)
                        // 登记前已被取消的竞态窗口：登记瞬间立即取消已登记的 Call。
                        if (probeCancelled.get()) call.cancel()
                    },
                    { probeCancelled.get() },
                )
            }
            val outcome = try {
                deferred.await()
            } catch (error: CancellationException) {
                // 外层取消（销毁/关闭编辑器）时 await 立即恢复，先取消本轮在途 Call 再向上抛。
                probeCancelled.set(true)
                probeCall.get()?.cancel()
                throw error
            }
            if (generation != vlmEditorGeneration) {
                // 旧探测迟到返回：当前编辑器状态可能正由新一轮探测占用，不触碰按钮。
                return@launch
            }
            probeStatus.text = outcome.message
            if (outcome.passed && saveOnPass) {
                persistVlmProfile(profile, outcome)
            }
            testButton.isEnabled = true
            saveButton.isEnabled = true
        }
        activeProbeJob = job
    }

    private suspend fun persistVlmProfile(profile: VlmProfile, outcome: VlmProbeOutcome) {
        val updated = currentConfig.upsertVlmProfile(profile)
        try {
            withContext(Dispatchers.IO) { store.saveConfig(updated) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            findViewById<TextView>(R.id.tvVlmProbeStatus).text = "模型测试通过，但保存失败；请核对本机存储后重试。"
            return
        }
        currentConfig = updated
        renderVlmProfiles()
        renderGroupedSummary()
        closeVlmEditor()
        findViewById<TextView>(R.id.tvConfigStatus).text =
            "已保存模型：${profile.displayName}（当前激活：${currentConfig.activeVlmProfile()?.displayName ?: "无"}）。${outcome.message}"
    }

    private fun deleteEditingProfile() {
        val id = editingVlmProfileId ?: return
        if (!storeReadable) return
        val updated = currentConfig.removeVlmProfile(id)
        val deleteButton = findViewById<Button>(R.id.btnDeleteVlmProfile)
        deleteButton.isEnabled = false
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { store.saveConfig(updated) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                findViewById<TextView>(R.id.tvVlmProbeStatus).text = "删除失败，请重试。"
                deleteButton.isEnabled = true
                return@launch
            }
            currentConfig = updated
            closeVlmEditor()
            renderVlmProfiles()
            renderGroupedSummary()
            findViewById<TextView>(R.id.tvConfigStatus).text = if (updated.vlmProfiles.isEmpty()) {
                "已删除模型；请添加多模态视觉大模型后再执行任务。"
            } else {
                "已删除模型，当前激活：${updated.activeVlmProfile()?.displayName.orEmpty()}"
            }
            deleteButton.isEnabled = true
        }
    }

    private fun confirmAndClearHistory(status: TextView) {
        if (!storeReadable) {
            status.text = "本机存储未就绪，请先恢复加密备份。"
            return
        }
        if (historyCount <= 0) {
            status.text = "当前暂无可清空的对话记录。"
            return
        }
        AlertDialog.Builder(this)
            .setTitle("清空对话记录")
            .setMessage("确定清空全部 $historyCount 条对话与任务记录吗？模型密钥、偏好记忆和外设绑定都会完整保留。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清空") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        StandaloneAgentHost.clearTaskHistory(store)
                    }
                    historyCount = 0
                    status.text = "已清空对话记录（密钥与外设配置已保留）"
                    renderGroupedSummary()
                }
            }
            .show()
    }

    private fun runtimeLogUsageLabel(): String =
        "${RuntimeLogStore.formatBytes(runtimeLogUsedBytes)} / ${currentConfig.runtimeLogQuotaMb} MB"

    private fun renderRuntimeLogSheet() {
        findViewById<TextView>(R.id.tvRuntimeLogUsage).text = runtimeLogUsageLabel()
    }

    private fun refreshRuntimeLogUsage() {
        if (!storeReadable) return
        lifecycleScope.launch {
            val used = withContext(Dispatchers.IO) {
                runCatching {
                    StandaloneAgentHost.runtimeLogStore(this@AgentSettingsActivity, store).usage().usedBytes
                }.getOrDefault(runtimeLogUsedBytes)
            }
            if (isDestroyed) return@launch
            runtimeLogUsedBytes = used
            renderRuntimeLogSheet()
            renderGroupedSummary()
        }
    }

    private fun confirmAndClearRuntimeLogs(status: TextView) {
        if (!storeReadable) {
            status.text = "本机存储未就绪，请先恢复加密备份。"
            return
        }
        AlertDialog.Builder(this)
            .setTitle("清空运行日志与截图")
            .setMessage("确定删除本机留存的全部任务运行日志与步骤截图吗？密钥、任务对话记录与设置都会保留。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清空") { _, _ ->
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            StandaloneAgentHost.clearRuntimeLogs(this@AgentSettingsActivity, store)
                        }
                        runtimeLogUsedBytes = 0L
                        renderRuntimeLogSheet()
                        renderGroupedSummary()
                        status.text = "已清空本机运行日志与截图"
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        status.text = "清空运行日志失败，请重试。"
                    }
                }
            }
            .show()
    }

    private fun exportRuntimeLogsTo(uri: Uri) {
        val status = findViewById<TextView>(R.id.tvConfigStatus)
        status.text = "正在后台打包运行日志与截图…"
        lifecycleScope.launch {
            try {
                val entryCount = withContext(Dispatchers.IO) {
                    val logs = StandaloneAgentHost.runtimeLogStore(this@AgentSettingsActivity, store)
                    val stream = checkNotNull(contentResolver.openOutputStream(uri))
                    stream.use { logs.exportZip(it) }
                }
                status.text = if (entryCount > 0) {
                    "运行日志与截图已打包导出（$entryCount 个文件）"
                } else {
                    "当前暂无可导出的运行日志与截图"
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                status.text = "导出运行日志失败，请核对保存位置后重试。"
            }
        }
    }

    private fun refreshAsrModelStatus(statusView: TextView, button: Button, provider: ApkAsrAssetProvider) {
        val status = provider.status()
        statusView.text = if (status.ready) {
            "离线语音识别模型：已就绪"
        } else {
            status.detail ?: "离线语音识别模型未就绪"
        }
        button.isEnabled = !status.ready
        button.text = if (status.ready) "离线语音模型已就绪" else "下载离线语音模型（约82MB）"
    }

    internal fun openWakeWordsSubpage() {
        closeSheet()
        inWakeWordsSubpage = true
        findViewById<View>(R.id.llSettingsMainView).visibility = View.GONE
        findViewById<View>(R.id.llWakeWordsView).visibility = View.VISIBLE
        refreshAsrModelStatus(
            findViewById(R.id.tvAsrModelStatus),
            findViewById(R.id.btnDownloadAsrModel),
            ApkAsrAssetProvider(applicationContext),
        )
    }

    internal fun closeWakeWordsSubpage() {
        asrDownloadCancelled.set(true)
        inWakeWordsSubpage = false
        findViewById<View>(R.id.llWakeWordsView).visibility = View.GONE
        findViewById<View>(R.id.llSettingsMainView).visibility = View.VISIBLE
    }

    internal fun openSheet(kind: SettingsSheetKind) {
        activeSheet = kind
        findViewById<TextView>(R.id.tvSheetTitle).text = kind.title
        val panels = mapOf(
            SettingsSheetKind.ESP_CONN to findViewById<View>(R.id.panelEspConn),
            SettingsSheetKind.POINTER_MODE to findViewById<View>(R.id.panelPointerMode),
            SettingsSheetKind.VOICE_SOURCE to findViewById<View>(R.id.panelVoiceSource),
            SettingsSheetKind.OTA to findViewById<View>(R.id.panelOta),
            SettingsSheetKind.MODEL_KEYS to findViewById<View>(R.id.panelModelKeys),
            SettingsSheetKind.EXECUTION_LIMIT to findViewById<View>(R.id.panelExecutionLimit),
            SettingsSheetKind.RUN_SCOPE to findViewById<View>(R.id.panelRunScope),
            SettingsSheetKind.STANDBY_CHECKUP to findViewById<View>(R.id.panelStandbyCheckup),
            SettingsSheetKind.RUNTIME_LOG to findViewById<View>(R.id.panelRuntimeLog),
            SettingsSheetKind.OPEN_API_SECURITY to findViewById<View>(R.id.panelComputerControl),
            SettingsSheetKind.BACKUP to findViewById<View>(R.id.panelBackup),
            SettingsSheetKind.HARD_STOP to findViewById<View>(R.id.panelHardStop),
        )
        panels.forEach { (k, v) -> v.visibility = if (k == kind) View.VISIBLE else View.GONE }
        if (kind == SettingsSheetKind.MODEL_KEYS) {
            renderVlmProfiles()
            if (currentConfig.vlmProfiles.isEmpty()) openVlmEditor(null)
        }
        if (kind == SettingsSheetKind.STANDBY_CHECKUP) renderStandbyCheckupSheet()
        if (kind == SettingsSheetKind.RUNTIME_LOG) {
            findViewById<EditText>(R.id.etRuntimeLogQuotaMb).setText(currentConfig.runtimeLogQuotaMb.toString())
            renderRuntimeLogSheet()
            refreshRuntimeLogUsage()
        }
        if (kind == SettingsSheetKind.OPEN_API_SECURITY) renderComputerControlSheet()
        findViewById<View>(R.id.flSheetBackdrop).visibility = View.VISIBLE
    }

    internal fun closeSheet() {
        activeSheet = null
        findViewById<View>(R.id.flSheetBackdrop).visibility = View.GONE
    }

    private fun renderStandbyCheckupSheet() {
        val serviceState = ObotAccessibilityService.state.value
        val toggleBtn = findViewById<Button>(R.id.btnSheetToggleStandby)
        toggleBtn.text = if (serviceState.standbyMode == StandbyMode.STANDALONE) {
            "停止后台独立待命"
        } else {
            "开启后台独立待命（闭眼休眠）"
        }
        val ignoringBattery = SeamlessRecoveryCoordinator.isIgnoringBatteryOptimizations(this)
        val keepAliveText = findViewById<TextView>(R.id.tvKeepAliveGuide)
        val batteryBtn = findViewById<Button>(R.id.btnBatteryUnrestricted)
        if (ignoringBattery) {
            keepAliveText.text = "电池已设为无限制；建议在系统多任务页下拉锁定欧宝卡片防清理"
            batteryBtn.text = "已无限制"
            batteryBtn.isEnabled = false
        } else {
            keepAliveText.text = "建议开启忽略电池优化，并在多任务页锁定欧宝卡片防杀后台"
            batteryBtn.text = "忽略电池优化"
            batteryBtn.isEnabled = true
        }
        val input = ReadinessCollector.collect(
            context = this,
            serviceState = serviceState,
            peripheral = StandaloneAgentHost.peripheralState.value,
            config = if (storeReadable) currentConfig else null,
            localDataError = if (storeReadable) null else "无法读取本机配置",
            ttsProbe = ttsProbe ?: DisabledTtsHealthProbe,
        )
        val report = ReadinessDiagnostics.evaluate(input)
        findViewById<TextView>(R.id.tvSheetCheckupSummary).text = report.overallSummary
        ReadinessRenderer.renderCheckupItems(
            context = this,
            container = findViewById(R.id.llSheetCheckupItems),
            items = report.items,
            highlightedItemId = report.items.firstOrNull { !it.ready }?.id,
            onFixClick = { item ->
                when (item.fixAction) {
                    QuickFixAction.OPEN_ACCESSIBILITY_SETTINGS,
                    QuickFixAction.SELF_HEAL_ACCESSIBILITY -> ReadinessNavigator.launchWithFallback(
                        this,
                        ReadinessNavigator.buildAccessibilitySettingsIntents(packageName),
                        "请在系统设置（辅助功能/无障碍）中开启欧宝。",
                    )
                    QuickFixAction.REQUEST_NOTIFICATION_PERMISSION,
                    QuickFixAction.OPEN_NOTIFICATION_SETTINGS -> ReadinessNavigator.launchWithFallback(
                        this,
                        ReadinessNavigator.buildNotificationSettingsIntents(packageName),
                        "请在系统设置中允许欧宝通知。",
                    )
                    QuickFixAction.REQUEST_RECORD_PERMISSION -> ReadinessNavigator.launchWithFallback(
                        this,
                        ReadinessNavigator.buildRecordPermissionSettingsIntents(packageName),
                        "请在系统设置 → 应用 → 欧宝 中允许麦克风权限。",
                    )
                    QuickFixAction.OPEN_BLUETOOTH_SETTINGS,
                    QuickFixAction.REQUEST_BLUETOOTH_PERMISSION -> ReadinessNavigator.launchWithFallback(
                        this,
                        ReadinessNavigator.buildBluetoothSettingsIntents(packageName),
                        "请在系统蓝牙设置中配对 obot 设备。",
                    )
                    QuickFixAction.OPEN_LOCATION_SETTINGS -> ReadinessNavigator.launchWithFallback(
                        this,
                        ReadinessNavigator.buildLocationSettingsIntents(packageName),
                        "请在系统设置中开启定位服务。",
                    )
                    QuickFixAction.OPEN_BATTERY_OPTIMIZATION_SETTINGS -> ReadinessNavigator.launchWithFallback(
                        this,
                        ReadinessNavigator.buildBatteryOptimizationIntents(packageName),
                        "请在系统设置中将欧宝设为不限制后台运行。",
                    )
                    QuickFixAction.RECONNECT_PERIPHERAL -> openSheet(SettingsSheetKind.ESP_CONN)
                    QuickFixAction.TEST_OFFLINE_TTS -> {
                        val statusView = findViewById<TextView>(R.id.tvConfigStatus)
                        statusView.text = "正在试播离线中文语音…"
                        ttsProbe?.speakTestPhrase(
                            text = "离线中文语音播报正常",
                            onDone = { statusView.text = "离线中文语音试播完成" },
                            onError = { err -> statusView.text = "离线语音试播失败：$err" },
                        )
                    }
                    QuickFixAction.OPEN_TTS_SETTINGS -> ReadinessNavigator.launchWithFallback(
                        this,
                        ReadinessNavigator.buildTtsSettingsIntents(packageName),
                        "请在系统设置中搜索「文字转语音」。",
                    )
                    QuickFixAction.OPEN_AGENT_SETTINGS -> openSheet(SettingsSheetKind.MODEL_KEYS)
                    QuickFixAction.RESTORE_BACKUP_IN_SETTINGS -> openSheet(SettingsSheetKind.BACKUP)
                    QuickFixAction.NONE -> Unit
                }
            },
        )
    }

    private fun routeInitialFocusSection(
        focusSection: String?,
        vlmBase: EditText,
    ) {
        val (sheet, targetView) = when (focusSection) {
            ReadinessDiagnostics.SECTION_VLM -> SettingsSheetKind.MODEL_KEYS to vlmBase
            ReadinessDiagnostics.SECTION_PERIPHERAL -> SettingsSheetKind.ESP_CONN to findViewById<Button>(R.id.btnOpenSystemBluetooth)
            ReadinessDiagnostics.SECTION_STANDBY -> SettingsSheetKind.STANDBY_CHECKUP to findViewById<Button>(R.id.btnSheetToggleStandby)
            ReadinessDiagnostics.SECTION_BACKUP -> SettingsSheetKind.BACKUP to findViewById<Button>(R.id.btnRestoreAgentBackup)
            else -> return
        }
        openSheet(sheet)
        targetView.post {
            if (!isDestroyed) {
                if (!targetView.requestFocus()) targetView.requestFocusFromTouch()
                targetView.parent?.requestChildFocus(targetView, targetView)
            }
        }
    }

    private fun voiceSourceLabel(mode: com.obot.app.agent.VoiceSourceMode): String = when (mode) {
        com.obot.app.agent.VoiceSourceMode.AUTO -> "自动跟随外设"
        com.obot.app.agent.VoiceSourceMode.PERIPHERAL -> "强制板载麦"
        com.obot.app.agent.VoiceSourceMode.PHONE -> "强制手机麦"
    }

    private fun bindVoiceSourceGroup() {
        val group = findViewById<RadioGroup>(R.id.rgVoiceSource)
        fun radioId(mode: com.obot.app.agent.VoiceSourceMode): Int = when (mode) {
            com.obot.app.agent.VoiceSourceMode.AUTO -> R.id.rbVoiceSourceAuto
            com.obot.app.agent.VoiceSourceMode.PERIPHERAL -> R.id.rbVoiceSourcePeripheral
            com.obot.app.agent.VoiceSourceMode.PHONE -> R.id.rbVoiceSourcePhone
        }
        group.check(radioId(currentConfig.voiceSourceMode))
        var voiceSourceListener: android.widget.RadioGroup.OnCheckedChangeListener? = null
        fun rollbackTo(previousMode: com.obot.app.agent.VoiceSourceMode) {
            // 程序化回滚先摘监听器，避免 check 在监听回调内重入。
            group.setOnCheckedChangeListener(null)
            group.check(radioId(previousMode))
            voiceSourceListener?.let { group.setOnCheckedChangeListener(it) }
        }
        // 最近一次成功落盘的模式：连续快速切换时回滚目标以此为准，不被在途保存的中间值污染。
        var lastSavedMode = currentConfig.voiceSourceMode
        val voiceSourceSaveMutex = Mutex()
        voiceSourceListener = android.widget.RadioGroup.OnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.rbVoiceSourcePeripheral -> com.obot.app.agent.VoiceSourceMode.PERIPHERAL
                R.id.rbVoiceSourcePhone -> com.obot.app.agent.VoiceSourceMode.PHONE
                else -> com.obot.app.agent.VoiceSourceMode.AUTO
            }
            val previousMode = currentConfig.voiceSourceMode
            if (mode == previousMode) return@OnCheckedChangeListener
            if (!storeReadable) {
                // 配置不可写：不改内存值，单选回滚到已保存模式并提示。
                rollbackTo(lastSavedMode)
                findViewById<TextView>(R.id.tvConfigStatus).text = "配置不可写，无法保存收音源策略"
                return@OnCheckedChangeListener
            }
            currentConfig = currentConfig.copy(voiceSourceMode = mode)
            val configToSave = currentConfig
            lifecycleScope.launch {
                voiceSourceSaveMutex.withLock {
                    val ok = runCatching { withContext(Dispatchers.IO) { store.saveConfig(configToSave) } }.isSuccess
                    if (ok) {
                        lastSavedMode = mode
                        if (currentConfig.voiceSourceMode == mode) {
                            findViewById<TextView>(R.id.tvConfigStatus).text = "收音源策略已保存：${voiceSourceLabel(mode)}"
                            StandaloneAgentHost.syncVoiceSourceMode(mode)
                        }
                    } else if (currentConfig.voiceSourceMode == mode) {
                        // 保存失败且用户未再次切换：回滚内存值与单选渲染到最后已保存模式。
                        // 用户已切到更新的选择时不回滚覆盖，由最新一次保存结果收口。
                        currentConfig = currentConfig.copy(voiceSourceMode = lastSavedMode)
                        rollbackTo(lastSavedMode)
                        // 固件侧可能仍停在更早模式（在途成功那次未下发）：回滚后按下发回滚模式对齐。
                        StandaloneAgentHost.syncVoiceSourceMode(lastSavedMode)
                        findViewById<TextView>(R.id.tvConfigStatus).text = "保存收音源策略失败，已恢复原设置，请重试"
                    }
                    renderGroupedSummary()
                }
            }
        }
        group.setOnCheckedChangeListener(voiceSourceListener)
    }

    private fun pointerPolicyDisplayLabel(policy: BlePointerPolicy): String = when (policy) {
        BlePointerPolicy.AUTO -> "自动优先直点"
        BlePointerPolicy.FORCE_ABS -> "蓝牙绝对触控"
        BlePointerPolicy.FORCE_REL -> "蓝牙相对鼠标回退"
    }

    private fun requestBackupPassphrase(uri: Uri, restore: Boolean) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
        }
        val status = findViewById<TextView>(R.id.tvConfigStatus)
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (restore) "验证并恢复备份" else "为备份设置独立口令")
            .setMessage(
                if (restore) {
                    "验证通过后将替换本机设置、密钥、任务历史和偏好记忆。"
                } else {
                    "请输入至少 12 个字符的口令。换机恢复需要此口令。"
                }
            )
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton(if (restore) "恢复" else "导出", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = input.text
                if (value.length < AgentBackup.MIN_PASSPHRASE_LENGTH) {
                    input.error = "请输入至少 12 个字符的备份口令"
                    return@setOnClickListener
                }
                val passphrase = CharArray(value.length) { value[it] }
                value.clear()
                dialog.dismiss()
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            if (restore) {
                                val minimalBefore = store.loadConfig().minimalMode
                                store.restoreBackup(readBackup(uri), passphrase)
                                val restored = store.loadConfig()
                                if (restored.minimalMode != minimalBefore) {
                                    store.saveConfig(restored.copy(minimalMode = minimalBefore))
                                }
                            } else {
                                val backup = store.exportBackup(passphrase)
                                val stream = checkNotNull(contentResolver.openOutputStream(uri, "wt"))
                                stream.use { it.write(backup.toByteArray(Charsets.UTF_8)) }
                                store.verifyBackup(readBackup(uri), passphrase)
                            }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        status.text = if (restore) "恢复失败。请核对文件和备份口令。" else "导出或回读验证失败。"
                        return@launch
                    } finally {
                        passphrase.fill('\u0000')
                    }
                    if (restore) {
                        val disconnected = runCatching {
                            StandaloneAgentHost.hardStop()
                            StandaloneAgentHost.disconnectPeripheral()
                        }
                        if (disconnected.isSuccess) {
                            recreate()
                        } else {
                            findViewById<Button>(R.id.btnSaveConfig).isEnabled = false
                            status.text = "已恢复备份；外设未能断开，请重新打开设置并连接。"
                        }
                    } else {
                        status.text = "加密备份已导出并通过回读验证。"
                        closeSheet()
                    }
                }
            }
        }
        dialog.setOnDismissListener { input.text.clear() }
        dialog.show()
    }

    private fun bindOtaControls(
        oneClickOtaBtn: Button,
        selectOtaBtn: Button,
        startOtaBtn: Button,
        abortOtaBtn: Button,
    ) {
        oneClickOtaBtn.setOnClickListener {
            StandaloneAgentHost.startBundledOtaUpgrade(applicationContext)
        }

        selectOtaBtn.setOnClickListener {
            pickOtaFirmware.launch(arrayOf("application/octet-stream", "*/*"))
        }

        startOtaBtn.setOnClickListener {
            StandaloneAgentHost.startOtaUpgrade(applicationContext)
        }

        abortOtaBtn.setOnClickListener {
            StandaloneAgentHost.abortOtaUpgrade()
        }
    }

    internal fun importOtaFirmware(uri: Uri) {
        val displayName = resolveFileName(uri)
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                val opened = runCatching { contentResolver.openInputStream(uri) }
                val stream = opened.getOrNull()
                if (opened.isFailure || stream == null) {
                    val detail = opened.exceptionOrNull()?.message ?: "文件流不可用"
                    StandaloneAgentHost.reportOtaSelectionError("无法读取所选固件文件（$displayName：$detail）")
                } else {
                    stream.use { input ->
                        StandaloneAgentHost.selectOtaFirmware(displayName, input)
                    }
                }
            }
        }
    }

    private fun resolveFileName(uri: Uri): String {
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        }
        return uri.lastPathSegment ?: "firmware.bin"
    }

    private fun readBackup(uri: Uri): String {
        val stream = checkNotNull(contentResolver.openInputStream(uri))
        return stream.source().buffer().use {
            require(!it.request(AgentBackup.MAX_BYTES + 1)) { "备份文件超限" }
            it.readUtf8()
        }
    }

    companion object {
        internal const val EXTRA_FOCUS_SECTION = "obot.extra.FOCUS_SECTION"
        internal var secretStoreFactory: ((Context) -> SecretStore)? = null
        internal var vlmTesterFactory: ((Context) -> VlmMultimodalTester)? = null
    }
}
