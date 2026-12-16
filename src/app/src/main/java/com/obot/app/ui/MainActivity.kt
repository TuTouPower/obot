package com.obot.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.obot.app.R
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.AgentScopeMode
import com.obot.app.agent.AndroidKeystoreSecretStore
import com.obot.app.agent.CapsulePhase
import com.obot.app.agent.LiveSessionState
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.PeripheralStatusSnapshot
import com.obot.app.agent.SecretStore
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.agent.TaskRecord
import com.obot.app.agent.TaskSummaryFormatter
import com.obot.app.bridge.BundledFirmwareComparator
import com.obot.app.bridge.FirmwareUpdateAvailability
import com.obot.app.bridge.HidMode
import com.obot.app.databinding.ActivityMainBinding
import com.obot.app.service.AccessibilitySelfHeal
import com.obot.app.service.ObotAccessibilityService
import com.obot.app.service.AutoRecoveryPreferences
import com.obot.app.service.EdgeCapsuleOverlayController
import com.obot.app.service.SeamlessRecoveryCoordinator
import com.obot.app.service.SelfHealAction
import com.obot.app.service.SelfHealRetryPolicy
import com.obot.app.service.StandbyMode
import com.obot.app.service.WakeIntentRouter
import com.obot.app.service.WakeTrigger
import com.obot.app.voice.VoiceRoutingPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("obot_recovery", MODE_PRIVATE) }
    private val agentStore by lazy {
        val secrets = secretStoreFactory?.invoke(this) ?: AndroidKeystoreSecretStore(this)
        LocalAgentStore(this, secrets)
    }

    private var loadedConfig: AgentConfig? = null
    private var taskRecords: List<TaskRecord> = emptyList()
    private var localConfigReady = false
    private var localDataError: String? = null
    private var message: String? = null
    private var copiedRecordId: String? = null
    private var lastRenderedChatDigest: String = ""

    private var pendingNotificationCheck = false
    private var pendingBluetoothReconnect = false
    private var pendingGoal: String? = null
    private var awaitingStandby = false
    private var highlightedCheckupId: String? = null
    private var ttsProbe: TtsHealthProbe? = null
    private var activityDestroyed = false

    private val clearToastRunnable = Runnable {
        if (!activityDestroyed && !isDestroyed) {
            binding.tvStatus.visibility = View.GONE
        }
    }

    private val clearCopyRunnable = Runnable {
        if (!activityDestroyed && !isDestroyed) {
            copiedRecordId = null
            lastRenderedChatDigest = ""
            render()
        }
    }

    private val bluetoothBondingPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (activityDestroyed || isDestroyed) return@registerForActivityResult
        val goal = pendingGoal.also { pendingGoal = null }
        val reconnect = pendingBluetoothReconnect.also { pendingBluetoothReconnect = false }
        if (results.values.all { it }) {
            if (highlightedCheckupId == "bluetooth_permission") highlightedCheckupId = null
            when {
                goal != null -> {
                    val blocker = evaluateCurrentReport().firstBlockerForLaunch(requireBluetoothForGoal = true)
                    if (blocker == null) dispatchUserInput(goal) else guideBlockedLaunch("发送任务", blocker)
                }
                reconnect -> reconnectPeripheralAsync()
                else -> showMessage("已授予蓝牙附近设备权限")
            }
        } else {
            spotlightItem("bluetooth_permission")
            val denied = results.filterValues { !it }.keys
            if (BlePermissions.permanentlyDenied(this, denied)) {
                showMessage("蓝牙权限已被永久拒绝，正打开应用权限设置…")
                launchSettingsWithFallback(
                    ReadinessNavigator.buildBluetoothPermissionSettingsIntents(packageName),
                    "请在系统设置 → 应用 → 欧宝 中授予附近设备权限。",
                )
            } else {
                showMessage("请授予蓝牙权限后再连接 ESP32 外设")
            }
        }
    }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (activityDestroyed || isDestroyed) return@registerForActivityResult
        val onlyCheck = pendingNotificationCheck.also { pendingNotificationCheck = false }
        if (!granted) {
            spotlightItem("notifications")
            val permanentlyDenied = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
            if (permanentlyDenied) {
                showMessage("通知权限已被永久拒绝，正打开通知设置…")
                launchSettingsWithFallback(
                    ReadinessNavigator.buildNotificationSettingsIntents(packageName),
                    "请在系统通知设置中允许欧宝通知。",
                )
            } else {
                showMessage("请允许通知，以便后台待命和随时停止。")
            }
        } else {
            // 授权落地后先刷新已进入待命的状态文案（t0179），再走既有续行。
            ObotAccessibilityService.instance?.refreshStandbyMessage()
            if (onlyCheck) {
                if (highlightedCheckupId == "notifications") highlightedCheckupId = null
                ensureSilentStandbyIfReady()
                showMessage("已允许待命与停止通知")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemePreferences.configStoreProvider = { ctx ->
            LocalAgentStore(ctx.applicationContext, secretStoreFactory?.invoke(ctx) ?: AndroidKeystoreSecretStore(ctx))
        }
        ThemePreferences.applySaved(this)
        super.onCreate(savedInstanceState)
        StandaloneAgentHost.ensureInitialized()
        StandaloneAgentHost.refreshBundledFirmware(applicationContext)
        StandaloneAgentHost.ensureUsbWatcher(applicationContext)
        StandaloneAgentHost.ensureBluetoothWatcher(applicationContext)
        binding = ActivityMainBinding.inflate(layoutInflater)
        binding.root.applyEdgeToEdgeInsets()
        setContentView(binding.root)
        if (redirectToMinimalHomeIfNeeded()) return

        binding.tvStatus.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = (999 * resources.displayMetrics.density)
            setColor(ContextCompat.getColor(this@MainActivity, R.color.toast_bg))
        }
        binding.viewRunningDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ContextCompat.getColor(this@MainActivity, R.color.brand_emerald))
        }

        ttsProbe = (ttsProbeFactory ?: { ctx, cb -> AndroidTtsHealthProbe(ctx, cb) })(
            this
        ) { render() }

        reloadLocalSettings()

        binding.btnEspBadge.setOnClickListener {
            openSettingsSection(ReadinessDiagnostics.SECTION_PERIPHERAL)
        }
        binding.btnStandbyBadge.setOnClickListener {
            when (ObotAccessibilityService.state.value.standbyMode) {
                StandbyMode.STANDALONE -> openSettingsSection(ReadinessDiagnostics.SECTION_STANDBY)
                StandbyMode.NONE -> startStandaloneStandby()
            }
        }
        binding.btnAgentSettings.setOnClickListener {
            openSettingsSection(null)
        }
        binding.btnVoiceWake.setOnClickListener {
            handleManualVoiceWakeClick()
        }
        binding.btnSendTask.setOnClickListener {
            handleSendMessageClick()
        }
        binding.etChatInput.setOnEditorActionListener { _, actionId, event ->
            val enterPressed = event?.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN &&
                !event.isShiftPressed
            if (actionId == EditorInfo.IME_ACTION_SEND || enterPressed) {
                handleSendMessageClick()
                true
            } else {
                false
            }
        }
        binding.btnMainHardStop.setOnClickListener {
            StandaloneAgentHost.hardStop()
            showMessage("已停止并立即释放外设")
        }
        binding.btnStopSpeaking.setOnClickListener {
            StandaloneAgentHost.stopSpeaking()
            showMessage("已停止语音播报")
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    ObotAccessibilityService.state.collect { state ->
                        render()
                        if (awaitingStandby && state.connected) {
                            awaitingStandby = false
                            autoStandby()
                        }
                    }
                }
                launch {
                    StandaloneAgentHost.peripheralState.collect { render() }
                }
                launch {
                    StandaloneAgentHost.otaState.collect { render() }
                }
                launch {
                    StandaloneAgentHost.sessionState.collect { render() }
                }
                launch {
                    StandaloneAgentHost.recordVersion.collect {
                        reloadLocalSettings()
                        render()
                    }
                }
            }
        }
        render()
        handleWakeIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        EdgeCapsuleOverlayController.setMainActivityVisible(true, this)
    }

    /** t0177：极简模式下主页入口一律重定向极简面板。 */
    private fun redirectToMinimalHomeIfNeeded(): Boolean {
        if (!runCatching { agentStore.loadConfig().minimalMode }.getOrDefault(false)) return false
        startActivity(Intent(this, BridgeHomeActivity::class.java).apply { putExtras(intent) })
        finish()
        return true
    }

    override fun onResume() {
        super.onResume()
        if (redirectToMinimalHomeIfNeeded()) return
        EdgeCapsuleOverlayController.setMainActivityVisible(true, this)
        reloadLocalSettings()
        SeamlessRecoveryCoordinator.trySilentAccessibilityHeal(
            context = this,
            rebindRunner = accessibilityRebindRunner,
        )
        if (AutoRecoveryPreferences.isAutoStandbyPreferred(this)) {
            ensureSilentStandbyIfReady()
        }
        StandaloneAgentHost.triggerAutoReconnectIfEligible(
            context = applicationContext,
            reason = "main_resume",
        )
        val report = evaluateCurrentReport()
        val resolvedHighlight = highlightedCheckupId?.let { id ->
            report.items.firstOrNull { it.id == id }?.ready == true
        } == true
        if (resolvedHighlight) {
            highlightedCheckupId = null
            message = null
        } else if (message != null && report.allReady) {
            message = null
        }
        render()
    }

    override fun onPause() {
        EdgeCapsuleOverlayController.setMainActivityVisible(false, this)
        super.onPause()
    }

    override fun onStop() {
        EdgeCapsuleOverlayController.setMainActivityVisible(false, this)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (redirectToMinimalHomeIfNeeded()) return
        reloadLocalSettings()
        handleWakeIntent(intent)
    }

    override fun onDestroy() {
        activityDestroyed = true
        EdgeCapsuleOverlayController.setMainActivityVisible(false, this)
        StandaloneAgentHost.clearUiVoiceStatusObserver()
        mainHandler.removeCallbacks(clearToastRunnable)
        mainHandler.removeCallbacks(clearCopyRunnable)
        ttsProbe?.shutdown()
        ttsProbe = null
        super.onDestroy()
    }

    private fun openSettingsSection(section: String?) {
        startActivity(
            Intent(this, AgentSettingsActivity::class.java).apply {
                if (section != null) {
                    putExtra(AgentSettingsActivity.EXTRA_FOCUS_SECTION, section)
                }
            }
        )
    }

    private fun handleWakeIntent(intent: Intent?) {
        val trigger = WakeIntentRouter.from(intent)
        if (trigger == WakeTrigger.NONE) return
        val component = AccessibilitySelfHeal.componentName(this)
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        )
        val snapshot = AccessibilitySelfHeal.snapshot(this, enabled)
        val decision = AccessibilitySelfHeal.decide(snapshot, component)
        when (decision.action) {
            SelfHealAction.SHOW_GUIDANCE -> {
                showMessage(decision.reason)
                return
            }
            SelfHealAction.REBIND -> {
                if (!attemptAccessibilityRebind(
                        component = component,
                        launchSettingsOnFailure = false,
                        limitMessage = "无障碍自愈重试已达上限，请在系统设置中手动开启服务",
                    )
                ) {
                    return
                }
            }
            SelfHealAction.NONE -> Unit
        }
        // NFC/USB 拉起在已连接外设时顺手开启一轮按需收音；无外设时保持仅待命，
        // 避免在配置缺失或未授权场景抢弹录音权限。
        // 收音走与 Activity 生命周期无关的执行器：autoStandby() 的 finish() 不会取消它。
        val phoneMicForced = loadedConfig?.voiceSourceMode == com.obot.app.agent.VoiceSourceMode.PHONE
        if (localConfigReady && trigger == WakeTrigger.NFC &&
            (StandaloneAgentHost.peripheralState.value.connected || phoneMicForced)
        ) {
            triggerDetachedVoiceCapture()
        }
        autoStandby()
    }

    private fun triggerDetachedVoiceCapture() {
        val appContext = applicationContext
        val store = agentStore
        wakeVoiceExecutor.execute {
            runCatching { StandaloneAgentHost.triggerManualVoiceListen(appContext, store) }
        }
    }

    private fun autoStandby() {
        val service = ObotAccessibilityService.instance
        val localReady = localConfigReady
        when {
            service == null -> {
                awaitingStandby = true
                showMessage("正在恢复无障碍服务绑定，就绪后自动进入待命…")
            }
            !localReady ->
                showMessage("请先在设置中完成模型密钥配置")
            else -> {
                service.startStandaloneStandby()
                prefs.edit().putInt(SELF_HEAL_ATTEMPTS, 0).apply()
                showMessage(null)
                finish()
            }
        }
    }

    internal fun startStandaloneStandby() {
        val blocker = evaluateCurrentReport().firstBlockerForLaunch(requireBluetoothForGoal = false)
        if (blocker != null) {
            guideBlockedLaunch("待命", blocker)
            return
        }
        val service = ObotAccessibilityService.instance ?: run {
            spotlightItem("accessibility")
            showMessage("请先开启无障碍看屏权限")
            return
        }
        highlightedCheckupId = null
        showMessage(null)
        service.startStandaloneStandby()
    }

    private fun ensureSilentStandbyIfReady() {
        val service = ObotAccessibilityService.instance ?: return
        when (ObotAccessibilityService.state.value.standbyMode) {
            // 已在待命时仅按当前通知授权刷新状态文案（设置页授权返回即生效）。
            StandbyMode.STANDALONE -> service.refreshStandbyMessage()
            StandbyMode.NONE -> if (localConfigReady) service.startStandaloneStandby()
            else -> Unit
        }
    }

    private fun handleManualVoiceWakeClick() {
        reloadLocalSettings()
        val peripheral = StandaloneAgentHost.peripheralState.value
        val mode = loadedConfig?.voiceSourceMode ?: com.obot.app.agent.VoiceSourceMode.AUTO
        val phoneAvailable = VoiceRoutingPolicy.usePhoneMic(mode, peripheral.connected, peripheral.micState)
        if (!peripheral.connected && !phoneAvailable) {
            spotlightItem("peripheral_link")
            showMessage("请先连接 ESP32 外设麦克风，或直接在输入框打字发送")
            return
        }
        binding.btnVoiceWake.isEnabled = false
        lifecycleScope.launch {
            val opened = withContext(Dispatchers.IO) {
                StandaloneAgentHost.triggerManualVoiceListen(applicationContext, agentStore) { msg ->
                    runOnUiThread { showMessage(msg) }
                }
            }
            if (!activityDestroyed && !isDestroyed) {
                binding.btnVoiceWake.isEnabled = true
                render()
                if (opened) {
                    showMessage(
                        when {
                            phoneAvailable && !StandaloneAgentHost.isRecordPermissionGranted() ->
                                "已请求麦克风录音权限；允许后将自动开始手机麦短时收音"
                            phoneAvailable -> "🎙️ 手机麦克风已开启短时收音，请直接说话…"
                            else -> "🎙️ ESP32 麦克风已开启免唤醒收听，请直接说话…"
                        }
                    )
                } else {
                    showMessage("语音通道繁忙、缺少权限或未就绪，请稍后重试或直接打字")
                }
            }
        }
    }

    private fun handleSendMessageClick() {
        val text = binding.etChatInput.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            showMessage("请输入要交代的任务内容")
            return
        }
        reloadLocalSettings()
        // 免口令会话不再以口令非空作为「会用到外设」的判据：按已配对/已连接外设决定是否需要蓝牙权限。
        val peripheral = StandaloneAgentHost.peripheralState.value
        val requireBt = !peripheral.connected && hasPairedPeripheral(peripheral)
        val blocker = evaluateCurrentReport().firstBlockerForLaunch(requireBluetoothForGoal = requireBt)
        if (blocker != null) {
            if (blocker.id == "bluetooth_permission") {
                val missing = BlePermissions.missing(this, BlePermissions.bonding())
                if (missing.isNotEmpty()) {
                    spotlightItem(blocker.id)
                    pendingGoal = text
                    bluetoothBondingPermissions.launch(missing.toTypedArray())
                    return
                }
            }
            guideBlockedLaunch("发送任务", blocker)
            return
        }
        binding.etChatInput.setText("")
        dispatchUserInput(text)
    }

    private fun dispatchUserInput(text: String) {
        highlightedCheckupId = null
        ensureSilentStandbyIfReady()
        val session = StandaloneAgentHost.sessionState.value
        if (session.phase == CapsulePhase.SPEAKING || session.speaking) {
            StandaloneAgentHost.stopSpeaking()
        }
        if (session.phase == CapsulePhase.ASKING && !session.pendingQuestion.isNullOrBlank()) {
            StandaloneAgentHost.submitTypedFollowUp(this, text, agentStore) { statusMsg ->
                runOnUiThread { showTransientIfErrorOrDone(statusMsg) }
            }
        } else {
            StandaloneAgentHost.startGoal(
                context = this,
                goal = text,
                store = agentStore,
                source = TaskRecord.SOURCE_TYPED,
                displayGoal = text,
            ) { statusMsg ->
                runOnUiThread { showTransientIfErrorOrDone(statusMsg) }
            }
        }
    }

    private fun showTransientIfErrorOrDone(statusMsg: String) {
        if (statusMsg.startsWith("执行中：") || statusMsg.startsWith("已完成第")) {
            return
        }
        showMessage(statusMsg)
    }

    private fun reloadLocalSettings() {
        localDataError = null
        val snapshotResult = runCatching { agentStore.loadSnapshot() }
        val snapshot = snapshotResult.getOrNull()
        loadedConfig = snapshot?.config
        localConfigReady = snapshot?.config?.isStandaloneReady() == true
        if (snapshotResult.isFailure) {
            localDataError = "无法读取本机配置，请在设置中验证并恢复备份。"
            taskRecords = emptyList()
            return
        }
        taskRecords = snapshot?.records.orEmpty()
    }

    private fun notificationGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun hasBluetoothConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun showMessage(text: String?) {
        if (activityDestroyed || isDestroyed) return
        message = text
        mainHandler.removeCallbacks(clearToastRunnable)
        if (!text.isNullOrBlank()) {
            mainHandler.postDelayed(clearToastRunnable, 2_800L)
        }
        render()
    }

    private fun render() {
        if (activityDestroyed || isDestroyed) return
        val serviceState = ObotAccessibilityService.state.value
        val peripheral = StandaloneAgentHost.peripheralState.value
        val liveSession = StandaloneAgentHost.sessionState.value
        val report = evaluateCurrentReport(serviceState, peripheral)

        renderTopEspBadge(peripheral)
        renderTopStandbyBadge(serviceState.standbyMode)

        ChatStreamRenderer.renderAlertStack(
            context = this,
            container = binding.llAlertStack,
            report = report,
            highlightedItemId = highlightedCheckupId,
            onFixClick = ::executeQuickFix,
            onRowTap = { item ->
                highlightedCheckupId = if (highlightedCheckupId == item.id) null else item.id
                showMessage("${item.title}：${item.reason}")
            },
        )

        val isRunning = liveSession.phase == CapsulePhase.RUNNING
        val isSpeaking = liveSession.phase == CapsulePhase.SPEAKING || liveSession.speaking
        binding.llSpeakingBar.visibility = if (isSpeaking) View.VISIBLE else View.GONE
        if (isSpeaking) {
            val preview = liveSession.speakingText.ifBlank { liveSession.stepText }.trim()
            binding.tvSpeakingSummary.text = if (preview.isNotBlank()) {
                "🔊 正在播报：$preview"
            } else {
                "🔊 正在语音播报回复…"
            }
        }
        binding.llChatInputBar.visibility = if (isRunning) View.GONE else View.VISIBLE
        binding.llRunningBar.visibility = if (isRunning) View.VISIBLE else View.GONE
        if (isRunning) {
            binding.tvRunningStep.text = liveSession.stepText.ifBlank { "正在操控屏幕…" }
        } else {
            binding.etChatInput.hint = getString(
                if (liveSession.phase == CapsulePhase.ASKING) {
                    R.string.chat_reply_hint
                } else {
                    R.string.chat_input_hint
                }
            )
            if (liveSession.phase == CapsulePhase.ASKING && liveSession.voiceListening) {
                binding.btnVoiceWake.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 8f * resources.displayMetrics.density
                    setColor(ContextCompat.getColor(this@MainActivity, R.color.standby_mac_bg))
                    setStroke(
                        (1.5f * resources.displayMetrics.density).toInt().coerceAtLeast(1),
                        ContextCompat.getColor(this@MainActivity, R.color.cyan_accent),
                    )
                }
            } else {
                binding.btnVoiceWake.setBackgroundResource(R.drawable.bg_chat_input)
            }
        }

        val firmwareUpdate = BundledFirmwareComparator.compare(
            peripheral.fwVersion,
            StandaloneAgentHost.otaState.value.bundledManifests[peripheral.boardProfile],
            peripheral.boardProfile,
        )
        val firmwareHint = when {
            peripheral.connected &&
                firmwareUpdate.availability == FirmwareUpdateAvailability.UPDATE_AVAILABLE ->
                "外设可升级至配套固件 v${firmwareUpdate.bundledVersion}，不影响当前使用"
            peripheral.connected &&
                peripheral.boardProfile !in com.obot.app.bridge.BoardProfiles.ALL ->
                firmwareUpdate.message
            else -> null
        }
        val bannerText = message ?: localDataError ?: firmwareHint
        if (!bannerText.isNullOrBlank()) {
            binding.tvStatus.text = bannerText
            binding.tvStatus.visibility = View.VISIBLE
        } else {
            binding.tvStatus.text = serviceState.message
            binding.tvStatus.visibility = View.GONE
        }

        renderChatIfChanged(taskRecords, liveSession, peripheral.activeWakeWord)
    }

    private fun renderTopEspBadge(
        peripheral: PeripheralStatusSnapshot,
    ) {
        val splitBrain = peripheral.connected && !peripheral.hidReady
        val online = peripheral.connected && peripheral.hidReady
        val baseLabel = when {
            splitBrain -> "输入未就绪"
            peripheral.connected && peripheral.mode == HidMode.USB_ABS -> "USB 直连"
            peripheral.connected && peripheral.mode == HidMode.BLE_ABS -> "蓝牙直触"
            peripheral.connected && peripheral.mode == HidMode.BLE_REL -> "蓝牙鼠标"
            peripheral.connected -> "外设已连"
            else -> "未连接"
        }
        val micSuffix = VoiceRoutingPolicy.micBadgeLabel(peripheral.connected, peripheral.micState)
        val label = baseLabel + micSuffix
        val bgRes = when {
            splitBrain -> R.color.header_badge_warn_bg
            online -> R.color.header_badge_ready_bg
            else -> R.color.header_badge_offline_bg
        }
        val fgRes = when {
            splitBrain -> R.color.header_badge_warn_fg
            online -> R.color.header_badge_ready_fg
            else -> R.color.header_badge_offline_fg
        }
        val dotColor = ContextCompat.getColor(
            this,
            when {
                splitBrain -> R.color.amber_accent
                online -> R.color.brand_emerald
                else -> R.color.danger_accent
            },
        )
        binding.btnEspBadge.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = (999 * resources.displayMetrics.density)
            setColor(ContextCompat.getColor(this@MainActivity, bgRes))
        }
        binding.viewEspDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }
        binding.tvEspBadgeText.text = label
        binding.tvEspBadgeText.setTextColor(ContextCompat.getColor(this, fgRes))
    }

    private data class BadgeStyle(val label: String, val bgRes: Int, val fgRes: Int, val dotRes: Int)

    private fun renderTopStandbyBadge(standbyMode: StandbyMode) {
        val style = when (standbyMode) {
            StandbyMode.STANDALONE -> BadgeStyle("闭眼待命", R.color.header_badge_ready_bg, R.color.header_badge_ready_fg, R.color.brand_emerald)
            StandbyMode.NONE -> BadgeStyle("开启待命", R.color.header_badge_idle_bg, R.color.header_badge_idle_fg, R.color.amber_accent)
        }
        binding.btnStandbyBadge.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = (999 * resources.displayMetrics.density)
            setColor(ContextCompat.getColor(this@MainActivity, style.bgRes))
        }
        binding.viewStandbyDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ContextCompat.getColor(this@MainActivity, style.dotRes))
        }
        binding.tvStandbyBadgeText.text = style.label
        binding.tvStandbyBadgeText.setTextColor(ContextCompat.getColor(this, style.fgRes))
    }

    private fun renderChatIfChanged(
        records: List<TaskRecord>,
        liveSession: LiveSessionState,
        activeWakeWord: String,
    ) {
        val scopeMode = loadedConfig?.scopeMode ?: AgentScopeMode.DAILY
        val nightBit = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        val digest = buildString {
            append(nightBit).append('|')
            append(scopeMode.name).append('|')
            append(copiedRecordId).append('|')
            append(activeWakeWord).append('|')
            append(liveSession.hashCode()).append('|')
            records.forEach { rec ->
                append(rec.id).append(':').append(rec.status).append(':').append(rec.notes.size).append(';')
            }
        }
        if (digest == lastRenderedChatDigest) return
        lastRenderedChatDigest = digest

        ChatStreamRenderer.renderChatStream(
            context = this,
            container = binding.llChatStream,
            records = records,
            liveSession = liveSession,
            activeWakeWord = activeWakeWord,
            copiedRecordId = copiedRecordId,
            scopeMode = scopeMode,
            onCopyRecord = ::copyTaskRecordToClipboard,
            onQuickSuggestion = { prompt ->
                binding.etChatInput.setText(prompt)
                binding.etChatInput.setSelection(prompt.length)
            },
            onResumeHandoff = {
                StandaloneAgentHost.resumeAfterStopOrHandoff(
                    context = this,
                    store = agentStore,
                    afterManualHandoff = true,
                ) { statusMsg ->
                    runOnUiThread { showTransientIfErrorOrDone(statusMsg) }
                }
            },
            onResumeStop = {
                StandaloneAgentHost.resumeAfterStopOrHandoff(
                    context = this,
                    store = agentStore,
                    afterManualHandoff = false,
                ) { statusMsg ->
                    runOnUiThread { showTransientIfErrorOrDone(statusMsg) }
                }
            },
            onReturnToApp = {
                binding.svChatStream.post {
                    if (!activityDestroyed && !isDestroyed) {
                        binding.svChatStream.fullScroll(View.FOCUS_DOWN)
                    }
                }
            },
            onDismissSession = { StandaloneAgentHost.dismissSessionOverlay() },
            onStopSpeaking = {
                StandaloneAgentHost.stopSpeaking()
                showMessage("已停止语音播报")
            },
        )
        binding.svChatStream.post {
            if (!activityDestroyed && !isDestroyed) {
                binding.svChatStream.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    private fun copyTaskRecordToClipboard(record: TaskRecord) {
        val copied = runCatching {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: error("剪贴板服务不可用")
            clipboard.setPrimaryClip(
                ClipData.newPlainText("obot_task_summary", TaskSummaryFormatter.formatForCopy(record))
            )
        }
        if (copied.isSuccess) {
            copiedRecordId = record.id
            lastRenderedChatDigest = ""
            mainHandler.removeCallbacks(clearCopyRunnable)
            mainHandler.postDelayed(clearCopyRunnable, 1_500L)
            showMessage("已复制结果与小账本摘录")
        } else {
            showMessage("复制失败：无法写入系统剪贴板")
        }
    }

    internal fun evaluateCurrentReport(
        serviceState: com.obot.app.service.SharingState = ObotAccessibilityService.state.value,
        peripheral: PeripheralStatusSnapshot = StandaloneAgentHost.peripheralState.value,
    ): CheckupReport {
        val probe = ttsProbe ?: DisabledTtsHealthProbe
        val input = ReadinessCollector.collect(
            context = this,
            serviceState = serviceState,
            peripheral = peripheral,
            config = loadedConfig,
            localDataError = localDataError,
            ttsProbe = probe,
        )
        return ReadinessDiagnostics.evaluate(input)
    }

    private fun guideBlockedLaunch(actionName: String, blocker: CheckupItem) {
        spotlightItem(blocker.id)
        showMessage("${actionName}受阻：${blocker.reason}")
    }

    private fun spotlightItem(itemId: String?) {
        highlightedCheckupId = itemId
        render()
    }

    internal fun executeQuickFix(item: CheckupItem) {
        when (item.fixAction) {
            QuickFixAction.NONE -> Unit
            QuickFixAction.SELF_HEAL_ACCESSIBILITY -> selfHealAccessibility()
            QuickFixAction.OPEN_ACCESSIBILITY_SETTINGS -> launchSettingsWithFallback(
                ReadinessNavigator.buildAccessibilitySettingsIntents(packageName),
                "无法直达无障碍页面，已打开系统设置。",
            )
            QuickFixAction.REQUEST_NOTIFICATION_PERMISSION -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notificationGranted()) {
                    pendingNotificationCheck = true
                    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    launchSettingsWithFallback(
                        ReadinessNavigator.buildNotificationSettingsIntents(packageName),
                        "无法直达通知设置，已打开应用或系统设置。",
                    )
                }
            }
            QuickFixAction.OPEN_NOTIFICATION_SETTINGS -> launchSettingsWithFallback(
                ReadinessNavigator.buildNotificationSettingsIntents(packageName),
                "无法直达通知设置，已打开应用或系统设置。",
            )
            QuickFixAction.REQUEST_RECORD_PERMISSION -> {
                val requested = runCatching { StandaloneAgentHost.recordPermissionRequester() }
                    .getOrDefault(false)
                if (!requested) {
                    showMessage("无法发起录音权限请求，请在系统设置中允许麦克风权限")
                }
            }
            QuickFixAction.REQUEST_BLUETOOTH_PERMISSION -> {
                val missing = BlePermissions.missing(this, BlePermissions.bonding())
                if (missing.isEmpty()) {
                    reconnectPeripheralAsync()
                } else {
                    pendingBluetoothReconnect = true
                    bluetoothBondingPermissions.launch(missing.toTypedArray())
                }
            }
            QuickFixAction.RECONNECT_PERIPHERAL -> reconnectPeripheralAsync()
            QuickFixAction.OPEN_BLUETOOTH_SETTINGS -> launchSettingsWithFallback(
                ReadinessNavigator.buildBluetoothSettingsIntents(packageName),
                "无法直达蓝牙设置，已打开系统设置，请配对 obot 设备。",
            )
            QuickFixAction.OPEN_LOCATION_SETTINGS -> launchSettingsWithFallback(
                ReadinessNavigator.buildLocationSettingsIntents(packageName),
                "无法直达定位设置，已打开应用或系统设置，请开启系统定位服务。",
            )
            QuickFixAction.OPEN_BATTERY_OPTIMIZATION_SETTINGS -> launchSettingsWithFallback(
                ReadinessNavigator.buildBatteryOptimizationIntents(packageName),
                "无法直达电池优化设置，请在系统设置中将欧宝设为不限制后台运行。",
            )
            QuickFixAction.TEST_OFFLINE_TTS -> {
                showMessage("正在试播离线中文语音…")
                ttsProbe?.speakTestPhrase(
                    text = "离线中文语音播报正常",
                    onDone = { showMessage("离线中文语音试播完成") },
                    onError = { err -> showMessage("离线语音试播失败：$err") },
                )
            }
            QuickFixAction.OPEN_TTS_SETTINGS -> launchSettingsWithFallback(
                ReadinessNavigator.buildTtsSettingsIntents(packageName),
                "当前系统未提供独立语音设置页，请在系统设置中搜索「文字转语音」。",
            )
            QuickFixAction.OPEN_AGENT_SETTINGS,
            QuickFixAction.RESTORE_BACKUP_IN_SETTINGS -> {
                openSettingsSection(item.focusSection)
            }
        }
    }

    private fun selfHealAccessibility() {
        val component = AccessibilitySelfHeal.componentName(this)
        if (attemptAccessibilityRebind(
                component = component,
                launchSettingsOnFailure = true,
                limitMessage = "无障碍自愈重试已达上限，正引导前往系统设置手动开启",
            )
        ) {
            showMessage("已触发无障碍服务重绑自愈，等待系统重新连接…")
        }
    }

    private fun attemptAccessibilityRebind(
        component: String,
        launchSettingsOnFailure: Boolean,
        limitMessage: String,
    ): Boolean {
        val attempts = prefs.getInt(SELF_HEAL_ATTEMPTS, 0)
        val lastMs = prefs.getLong(SELF_HEAL_LAST_MS, 0L)
        val nowMs = SystemClock.elapsedRealtime()
        if (!SelfHealRetryPolicy.allow(attempts, nowMs - lastMs)) {
            showMessage(limitMessage)
            if (launchSettingsOnFailure) {
                launchSettingsWithFallback(
                    ReadinessNavigator.buildAccessibilitySettingsIntents(packageName),
                    "无法直达无障碍页面，已打开系统设置。",
                )
            }
            return false
        }
        val rebound = runCatching {
            (accessibilityRebindRunner ?: AccessibilitySelfHeal::applyRebind)(this, component)
        }
        if (rebound.isFailure) {
            showMessage("无障碍一键自愈受系统限制，正引导前往无障碍设置手动开启")
            if (launchSettingsOnFailure) {
                launchSettingsWithFallback(
                    ReadinessNavigator.buildAccessibilitySettingsIntents(packageName),
                    "无法直达无障碍页面，已打开系统设置。",
                )
            }
            return false
        }
        prefs.edit()
            .putInt(SELF_HEAL_ATTEMPTS, attempts + 1)
            .putLong(SELF_HEAL_LAST_MS, nowMs)
            .apply()
        return true
    }

    private fun reconnectPeripheralAsync() {
        reloadLocalSettings()
        val peripheral = StandaloneAgentHost.peripheralState.value
        // 免口令：直接发起重连，未配对过外设才引导去设置页配对。
        if (!peripheral.connected && !hasPairedPeripheral(peripheral)) {
            openSettingsSection(ReadinessDiagnostics.SECTION_PERIPHERAL)
            return
        }
        showMessage("正在连接外设并核对配对状态…")
        lifecycleScope.launch {
            val reconnect = peripheralReconnectRunner
                ?: { ctx -> StandaloneAgentHost.connectPeripheral(ctx) }
            val snap = withContext(Dispatchers.IO) {
                reconnect(applicationContext)
            }
            showMessage(snap.lastError ?: snap.linkSummary)
        }
    }

    /**
     * 已配对/已连接外设判定：免口令会话没有口令可作判据，重连与蓝牙权限前置只按系统绑定状态。
     * 已连接或状态已标记已绑定时直接成立；缺蓝牙权限时以「曾成功连接过外设」的偏好为证据；
     * 有权限时枚举系统已配对设备。
     */
    internal fun hasPairedPeripheral(
        peripheral: PeripheralStatusSnapshot = StandaloneAgentHost.peripheralState.value,
    ): Boolean {
        if (peripheral.connected || peripheral.blePaired == true) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasBluetoothConnectPermission()) {
            return AutoRecoveryPreferences.isAutoReconnectPreferred(this)
        }
        return runCatching {
            @Suppress("DEPRECATION")
            (android.bluetooth.BluetoothAdapter.getDefaultAdapter()?.bondedDevices ?: emptySet()).any {
                it.name?.startsWith(com.obot.app.bridge.BleControlGatt.DEVICE_NAME_PREFIX) == true
            }
        }.getOrDefault(false)
    }

    private fun launchSettingsWithFallback(candidates: List<Intent>, fallbackHint: String) {
        val hint = ReadinessNavigator.launchWithFallback(this, candidates, fallbackHint)
        if (hint != null) showMessage(hint)
    }

    internal fun highlightedCheckupItemId(): String? = highlightedCheckupId

    companion object {
        private const val SELF_HEAL_ATTEMPTS = "self_heal_attempts"
        private const val SELF_HEAL_LAST_MS = "self_heal_last_ms"
        internal var secretStoreFactory: ((Context) -> SecretStore)? = null
        internal var ttsProbeFactory: ((Context, () -> Unit) -> TtsHealthProbe)? = null
        internal var accessibilityRebindRunner: ((Context, String) -> Unit)? = null
        internal var peripheralReconnectRunner: (suspend (Context) -> PeripheralStatusSnapshot)? = null
        private val wakeVoiceExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "obot-wake-voice").apply { isDaemon = true }
        }
    }
}
