package com.obot.app.agent

import android.Manifest
import android.app.KeyguardManager
import android.bluetooth.BluetoothDevice
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.MediaStore
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.location.Location
import android.location.LocationManager
import android.media.ImageReader
import android.os.HandlerThread
import android.view.Surface
import android.os.Environment
import android.provider.ContactsContract
import android.provider.Telephony
import android.webkit.MimeTypeMap
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.obot.app.bridge.AssetBundledFirmwareSource
import com.obot.app.bridge.BleBridgeSession
import com.obot.app.bridge.BleDeviceDiscovery
import com.obot.app.bridge.BleGattTransport
import com.obot.app.bridge.peripheralConnectErrorMessage
import com.obot.app.bridge.BleHidClient
import com.obot.app.bridge.BoardProfiles
import com.obot.app.bridge.BleHogpCoordinator
import com.obot.app.bridge.BleHogpPolicy
import com.obot.app.bridge.BundledFirmwareImage
import com.obot.app.bridge.BundledFirmwareLoader
import com.obot.app.bridge.BundledFirmwareManifest
import com.obot.app.bridge.BundledFirmwareManifests
import com.obot.app.bridge.BundledFirmwareManifestParser
import com.obot.app.bridge.BundledFirmwareSource
import com.obot.app.bridge.HidProtocol
import com.obot.app.bridge.BleOtaClient
import com.obot.app.bridge.BleOtaGatt
import com.obot.app.bridge.ControlTransport
import com.obot.app.bridge.AndroidWiredEndpointSource
import com.obot.app.bridge.HidLinkException
import com.obot.app.bridge.HidMode
import com.obot.app.bridge.OtaImageValidator
import com.obot.app.bridge.OtaPhase
import com.obot.app.bridge.OtaProtocolParser
import com.obot.app.bridge.OtaTransport
import com.obot.app.bridge.OtaUpgradeOutcome
import com.obot.app.bridge.PeripheralConnectFailureTracker
import com.obot.app.bridge.UsbCdcDeviceFilter
import com.obot.app.bridge.UsbCdcTransport
import com.obot.app.bridge.UsbPeripheralKey
import com.obot.app.bridge.UsbSerialEndpoint
import com.obot.app.bridge.ValidatedOtaImage
import com.obot.app.bridge.WiredEndpointSource
import com.obot.app.executor.AndroidBleAbsProbe
import com.obot.app.executor.PointerExecutor
import com.obot.app.executor.SharedPrefsBlePointerPreferenceStore
import com.obot.app.input.TextInputRouter
import com.obot.app.service.AccessibilityUiObserver
import com.obot.app.service.BluetoothPeripheralWatcher
import com.obot.app.service.ObotAccessibilityService
import com.obot.app.service.AutoRecoveryPreferences
import com.obot.app.service.CaptureShotResult
import com.obot.app.service.OnDemandFrameSource
import com.obot.app.service.UsbPeripheralWatcher
import com.obot.app.ui.MainActivity
import com.obot.app.voice.AudioRecordPhoneMicCapture
import com.obot.app.voice.FilteredVoiceFeedback
import com.obot.app.voice.PhoneMicCapture
import com.obot.app.voice.PhoneMicPermission
import com.obot.app.ui.PermissionRequestActivity
import com.obot.app.voice.StandaloneVoiceRuntime
import com.obot.app.voice.VoiceDialogState
import com.obot.app.voice.VoiceRoutingPolicy
import com.obot.app.voice.VoiceNotice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal object BleAutoReconnectBackoff {
    private val DELAYS_MS = longArrayOf(2_000L, 4_000L, 8_000L, 15_000L, 30_000L, 60_000L)
    // HID 已挂载但私有 GATT 持续 MTU 超时：按连续失败次数从 15 秒起逐档递增并封顶 10 分钟。
    private val MTU_TIMEOUT_DELAYS_MS = longArrayOf(15_000L, 30_000L, 60_000L, 120_000L, 300_000L, 600_000L)
    const val MAX_BACKGROUND_ATTEMPTS = 12

    fun delayForAttempt(attempt: Int, mountedMtuTimeouts: Int = 0): Long {
        val table = if (mountedMtuTimeouts > 0) MTU_TIMEOUT_DELAYS_MS else DELAYS_MS
        val index = if (mountedMtuTimeouts > 0) {
            (mountedMtuTimeouts - 1).coerceAtLeast(0)
        } else {
            attempt.coerceAtLeast(0)
        }
        return table[index.coerceAtMost(table.lastIndex)]
    }
}

/** 会话自动重连退避策略：普通断链保持默认短延迟，已挂载 MTU 超时按连续失败次数退避。 */
internal fun sessionReconnectDelayForAttempt(
    attempt: Int,
    defaultDelayMs: Long,
    tracker: PeripheralConnectFailureTracker?,
): Long = if (tracker != null && tracker.usesMtuTimeoutBackoff) {
    BleAutoReconnectBackoff.delayForAttempt(
        attempt,
        mountedMtuTimeouts = tracker.consecutiveMtuTimeouts,
    )
} else {
    defaultDelayMs
}

internal data class OtaUiState(
    val active: Boolean = false,
    val selectedImage: ValidatedOtaImage? = null,
    val selectedSummary: String = "未选择固件包",
    val phase: OtaPhase? = null,
    val progressPercent: Int = 0,
    val statusMessage: String = "",
    val errorMessage: String? = null,
    val bundledManifests: Map<String, BundledFirmwareManifest> = emptyMap(),
    val bundledError: String? = null,
)

/** 生产入口总装：管理蓝牙执行桥、按需取屏画面源、语音交互、无线固件升级、跨应用胶囊状态与全局急停。 */
internal object StandaloneAgentHost {
    private const val TAG = "ObotStandalone"
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val emergencyExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "obot-hard-stop").apply { isDaemon = true }
    }
    private val taskRunning = AtomicBoolean(false)
    private val atomicRunning = AtomicBoolean(false)
    /** 宿主原子执行槽的持有者代次：急停强制释放后，旧动作 finally 只能按自己的 token 释放。 */
    private val atomicClaimSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private var activeAtomicClaim = 0L
    /** 当前原子槽是否可被急停强制释放（日志清空不可中断，需等待其自行释放）。 */
    private var activeAtomicClaimInterruptible = false
    /** JVM 单测接缝：在持有 executionLock 的领取临界区内、注册急停回调前回调。 */
    @Volatile internal var atomicAcquireHookForTest: (() -> Unit)? = null
    private val otaRunning = AtomicBoolean(false)
    private val executionLock = Any()
    private val otaCancelled = AtomicBoolean(false)
    private val peripheralFlow = MutableStateFlow(PeripheralStatusSnapshot())
    private val otaFlow = MutableStateFlow(OtaUiState())
    private val sessionFlow = MutableStateFlow(LiveSessionState())
    private val recordVersionFlow = MutableStateFlow(0L)
    private val vlmHttpClient: OkHttpClient = VlmClient.defaultHttpClient()

    val peripheralState: StateFlow<PeripheralStatusSnapshot> = peripheralFlow.asStateFlow()
    val otaState: StateFlow<OtaUiState> = otaFlow.asStateFlow()
    val sessionState: StateFlow<LiveSessionState> = sessionFlow.asStateFlow()
    val recordVersion: StateFlow<Long> = recordVersionFlow.asStateFlow()

    internal var otaTransportFactory: ((Context) -> OtaTransport)?
        get() = otaCoordinator.otaTransportFactory
        set(value) {
            otaCoordinator.otaTransportFactory = value
        }

    internal var testBundledFirmwareSource: BundledFirmwareSource?
        get() = otaCoordinator.testBundledFirmwareSource
        set(value) {
            otaCoordinator.testBundledFirmwareSource = value
        }

    private val reconnectExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "obot-ble-autoreconnect").apply { isDaemon = true }
    }
    private val autoReconnectInFlight = AtomicBoolean(false)
    private val connectLock = Any()
    private val connectInFlight = AtomicInteger(0)
    private val disconnectEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    private var pendingReconnectCancel: (() -> Unit)? = null
    private var reconnectGeneration: Long = 0L

    @Volatile internal var lastAppContext: Context? = null
    @Volatile private var runtimeLogs: RuntimeLogStore? = null
    @Volatile private var session: BleBridgeSession? = null
    @Volatile private var transport: BleGattTransport? = null
    internal var wiredSession: WiredSession?
        get() = sessionCoordinator.wiredSession
        set(value) {
            sessionCoordinator.wiredSession = value
        }

    internal var wiredEndpointSource: WiredEndpointSource?
        get() = sessionCoordinator.wiredEndpointSource
        set(value) {
            sessionCoordinator.wiredEndpointSource = value
        }
    /** 测试接缝：覆盖 USB 拔线后的蓝牙回退动作，避免单测触达真实 BluetoothManager。 */
    @Volatile internal var bleRestoreOverride: ((Context) -> Unit)? = null
    @Volatile private var clientOverride: BleHidClient? = null
    @Volatile private var pointerExecutor: PointerExecutor? = null
    @Volatile private var textRouter: TextInputRouter? = null
    @Volatile private var voiceRuntime: StandaloneVoiceRuntime? = null
    private val voiceTranscriptTracker = VoiceTranscriptTracker()
    @Volatile private var uiVoiceStatusObserver: ((String) -> Unit)? = null
    @Volatile internal var testVlmHttpClient: OkHttpClient? = null
    internal var autoReconnectConnector: ((Context) -> PeripheralStatusSnapshot)?
        get() = sessionCoordinator.autoReconnectConnector
        set(value) {
            sessionCoordinator.autoReconnectConnector = value
        }
    internal var autoReconnectScheduler: ((Long, () -> Unit) -> () -> Unit)?
        get() = sessionCoordinator.autoReconnectScheduler
        set(value) {
            sessionCoordinator.autoReconnectScheduler = value
        }
    internal var bondedPeripheralChecker: ((Context) -> Boolean)?
        get() = sessionCoordinator.bondedPeripheralChecker
        set(value) {
            sessionCoordinator.bondedPeripheralChecker = value
        }
    @Volatile internal var hogpPolicy: BleHogpPolicy = BleHogpPolicy.DEFAULT
    @Volatile internal var hidInputMountedChecker: (() -> Boolean)? = null
    /** 仅在 JVM 单测覆盖建链失败到外设状态 lastError 的接线；空值走真实 GATT 传输。 */
    internal var peripheralGattConnectOverride: ((BleGattTransport, BluetoothDevice) -> Boolean)? = null
    internal val connectFailureTracker = PeripheralConnectFailureTracker(
        hidInputMounted = {
            hidInputMountedChecker?.invoke() ?: BleHogpCoordinator.isPeripheralInputDeviceMounted()
        },
    )
    @Volatile internal var phoneMicCaptureProvider: (Context) -> PhoneMicCapture = { defaultPhoneMicCapture() }

    /** 外设主动事件读取配置的存储工厂；JVM 单测可注入内存存储验证 BOOT/开麦最小模式接线。 */
    @Volatile internal var peripheralEventStoreFactory: (Context) -> LocalAgentStore =
        { ctx -> LocalAgentStore(ctx, AndroidKeystoreSecretStore(ctx)) }
    /** 测试接缝：覆盖连接/重连时的收音模式解析；为 null 时读已保存配置。 */
    @Volatile internal var voiceSourceModeResolver: (() -> VoiceSourceMode)? = null
    /** 测试接缝：覆盖原子动作围栏的作用域解析；为 null 时读已保存配置（回落 DAILY）。 */
    @Volatile internal var scopeModeProvider: (() -> AgentScopeMode)? = null
    @Volatile internal var recordPermissionChecker: (Context) -> Boolean = { ctx ->
        ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
    @Volatile internal var recordPermissionRequester: () -> Boolean = defaultRecordPermissionRequester()
    internal var externalStorageManagerChecker: () -> Boolean
        get() = com.obot.app.device.DeviceCapabilityService.externalStorageManagerChecker
        set(value) {
            com.obot.app.device.DeviceCapabilityService.externalStorageManagerChecker = value
        }
    internal var cameraPhotoCapture: (Context) -> ByteArray?
        get() = com.obot.app.device.DeviceCapabilityService.cameraPhotoCapture
        set(value) {
            com.obot.app.device.DeviceCapabilityService.cameraPhotoCapture = value
        }
    internal var currentLocationFetcher: (Context, Boolean) -> com.obot.app.api.ApiLocationResult
        get() = com.obot.app.device.DeviceCapabilityService.currentLocationFetcher
        set(value) {
            com.obot.app.device.DeviceCapabilityService.currentLocationFetcher = value
        }
    @Volatile private var lastFirmwareHidReady: Boolean = false
    @Volatile private var lastFirmwareBleHidReady: Boolean = false
    @Volatile private var registeredInputManager: InputManager? = null
    @Volatile private var registeredInputListener: InputManager.InputDeviceListener? = null

    internal fun isRecordPermissionGranted(): Boolean =
        lastAppContext?.let { recordPermissionChecker(it) } ?: false

    private fun defaultPhoneMicCapture(): PhoneMicCapture =
        AudioRecordPhoneMicCapture(
            onCaptureActive = { active ->
                ObotAccessibilityService.instance?.setMicrophoneForeground(active) ?: false
            },
        )

    /**
     * 待命态录音权限入口：主界面可能已 finish，改由透明 Activity 承载系统请求，
     * 并同时投递带 PendingIntent 的通知，避免后台拉起 Activity 被系统拦截时静默失败。
     */
    private fun defaultRecordPermissionRequester(): () -> Boolean = {
        val context = lastAppContext
        if (context == null) {
            false
        } else {
            VoiceNotice.showPermissionRequest(context)
            PermissionRequestActivity.requestRecordAudio(context)
        }
    }

    /** 系统录音权限结果：允许后补开被拦下的收音，拒绝时给出通知+文案引导。 */
    internal fun onRecordPermissionResult(granted: Boolean) {
        val context = lastAppContext ?: return
        if (granted) VoiceNotice.clearPermission(context) else VoiceNotice.showPermissionDenied(context)
        voiceRuntime?.onPhonePermissionResult(granted)
    }

    /** 主界面销毁后释放其状态观察者，待命态语音状态改走通知兜底。 */
    internal fun clearUiVoiceStatusObserver() {
        uiVoiceStatusObserver = null
    }

    fun isTaskRunning(): Boolean = taskRunning.get()

    fun isExecutionBusy(): Boolean = taskRunning.get() || atomicRunning.get() || otaRunning.get()

    fun ensureInitialized() {
        synchronized(lock) {
            if (AgentStopHub.isDefaultHid()) {
                AgentStopHub.installHid(object : HidControl {
                    override fun releaseAll() {
                        releasePeripheral()
                    }
                })
            }
            AgentStopHub.installStopListener {
                voiceRuntime?.cancelAll()
                sessionFlow.update { current ->
                    when (current.phase) {
                        CapsulePhase.RUNNING, CapsulePhase.ASKING -> current.copy(
                            phase = CapsulePhase.STOPPED,
                            stepText = "已停止",
                            voiceListening = false,
                            speaking = false,
                            speakingText = "",
                        )
                        CapsulePhase.SPEAKING -> LiveSessionState()
                        else -> current.copy(speaking = false, speakingText = "")
                    }
                }
            }
        }
    }

    /** 随时打断并终止当前 TTS 语音播报（解除外设静音并收起纯播报胶囊，不影响已完成记录或待回答追问）。 */
    fun stopSpeaking() {
        voiceRuntime?.speech?.cancel()
        applySpeakingState(speaking = false, text = "")
    }

    private fun onVoiceSpeakingChanged(speaking: Boolean, text: String) {
        val effective = speaking && (voiceRuntime?.speech?.isSpeaking() != false)
        applySpeakingState(effective, text)
    }

    private fun applySpeakingState(speaking: Boolean, text: String) {
        sessionFlow.update { cur ->
            if (speaking) {
                val clean = text.trim()
                when (cur.phase) {
                    CapsulePhase.HIDDEN -> cur.copy(
                        phase = CapsulePhase.SPEAKING,
                        stepText = clean,
                        speaking = true,
                        speakingText = clean,
                    )
                    CapsulePhase.SPEAKING -> cur.copy(
                        stepText = clean.ifBlank { cur.stepText },
                        speaking = true,
                        speakingText = clean.ifBlank { cur.speakingText },
                    )
                    else -> cur.copy(
                        speaking = true,
                        speakingText = clean,
                    )
                }
            } else {
                when (cur.phase) {
                    CapsulePhase.SPEAKING -> LiveSessionState()
                    else -> if (cur.speaking || cur.speakingText.isNotEmpty()) {
                        cur.copy(speaking = false, speakingText = "")
                    } else {
                        cur
                    }
                }
            }
        }
    }

    fun dismissSessionOverlay() {
        val currentPhase = sessionFlow.value.phase
        if (currentPhase != CapsulePhase.RUNNING) {
            voiceRuntime?.cancelAll()
        }
        sessionFlow.update { current ->
            if (current.phase == CapsulePhase.RUNNING) current else LiveSessionState()
        }
    }

    internal fun updateSessionForPreviewOrTest(state: LiveSessionState) {
        sessionFlow.value = state
    }

    internal var usbWatcher: UsbPeripheralWatcher?
        get() = sessionCoordinator.usbWatcher
        set(value) {
            sessionCoordinator.usbWatcher = value
        }

    internal var bluetoothWatcher: BluetoothPeripheralWatcher?
        get() = sessionCoordinator.bluetoothWatcher
        set(value) {
            sessionCoordinator.bluetoothWatcher = value
        }

    private fun closeWiredLocked() = sessionCoordinator.closeWiredLocked()

    fun triggerAutoReconnectIfEligible(
        context: Context,
        reason: String = "resume",
    ) = sessionCoordinator.triggerAutoReconnectIfEligible(context, reason)

    private fun scheduleBluetoothReconnect(appContext: Context, reason: String) =
        sessionCoordinator.scheduleBluetoothReconnect(appContext, reason)

    private fun cancelBackgroundReconnectLocked(): Unit = sessionCoordinator.cancelBackgroundReconnectLocked()

    private fun hasBluetoothConnectPerm(context: Context): Boolean =
        sessionCoordinator.hasBluetoothConnectPerm(context)

    private fun checkHasBondedPeripheral(context: Context): Boolean =
        sessionCoordinator.checkHasBondedPeripheral(context)

    private fun scheduleBackgroundReconnect(
        appContext: Context,
        attempt: Int,
        delayMs: Long,
    ) = sessionCoordinator.scheduleBackgroundReconnect(appContext, attempt, delayMs)

    internal val sessionCoordinator = PeripheralSessionCoordinator(
        lock = lock,
        reconnectExecutor = reconnectExecutor,
        updatePeripheral = { transform -> updatePeripheral(transform) },
        peripheralSnapshot = { peripheralFlow.value },
        installControlStack = { appContext, client, identity, kind ->
            installControlStackLocked(appContext, client, identity, kind)
        },
        closeSession = { closeSessionLocked() },
        cancelBackgroundReconnect = { cancelBackgroundReconnectLocked() },
        connectBle = { context -> connectPeripheral(context) },
        hasBleSession = { session != null || clientOverride != null },
        clearPointerStack = {
            pointerExecutor = null
            textRouter = null
            lastFirmwareHidReady = false
            lastFirmwareBleHidReady = false
        },
        ensureInitialized = { ensureInitialized() },
        refreshBundledFirmware = { context -> refreshBundledFirmware(context) },
        bleRestoreOverrideProvider = { bleRestoreOverride },
        appContextProvider = { lastAppContext },
        setAppContext = { context -> lastAppContext = context },
        applyKeepAwake = { context -> applyKeepAwakeFromConfig(context) },
        connectInFlightCount = { connectInFlight.get() },
        hasClientOverride = { clientOverride != null },
        activeClientConnected = { activeClient()?.connected == true },
        otaRunning = otaRunning,
        reconnectDelayForAttempt = ::backgroundReconnectDelayMs,
        initialReconnectDelayMs = {
            if (connectFailureTracker.usesMtuTimeoutBackoff) backgroundReconnectDelayMs(0) else 0L
        },
    )

    private fun backgroundReconnectDelayMs(attempt: Int): Long =
        BleAutoReconnectBackoff.delayForAttempt(
            attempt,
            mountedMtuTimeouts = connectFailureTracker.consecutiveMtuTimeouts,
        )

    fun ensureUsbWatcher(context: Context) = sessionCoordinator.ensureUsbWatcher(context)

    fun ensureBluetoothWatcher(context: Context) = sessionCoordinator.ensureBluetoothWatcher(context)

    internal fun handleUsbAttached(context: Context, deviceKey: UsbPeripheralKey?) =
        sessionCoordinator.handleUsbAttached(context, deviceKey)

    internal fun handleUsbDetached(context: Context, deviceKey: UsbPeripheralKey?): PeripheralStatusSnapshot =
        sessionCoordinator.handleUsbDetached(context, deviceKey)

    internal fun attachWiredControl(
        context: Context,
        endpoint: UsbSerialEndpoint,
        deviceKey: UsbPeripheralKey? = null,
    ): PeripheralStatusSnapshot = sessionCoordinator.attachWiredControl(context, endpoint, deviceKey)

    internal fun detachWiredControl(context: Context): PeripheralStatusSnapshot =
        sessionCoordinator.detachWiredControl(context)

    internal fun awaitReconnectExecutorForTest(timeoutMs: Long = 3_000L) {
        reconnectExecutor.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS)
    }


    /**
     * 连接外设控制通道。`targetAddress` 非空时只连该 MAC（扫码/选板场景），
     * 不会退回「上次设备/首个已绑板」，避免多板环境下连错板。
     */
    fun connectPeripheral(
        context: Context,
        targetAddress: String? = null,
    ): PeripheralStatusSnapshot {
        val appContext = context.applicationContext
        lastAppContext = appContext
        ensureInitialized()
        refreshBundledFirmware(appContext)
        // 有线控制已就绪时禁止并行打开 GATT 会话，避免双写。
        if (wiredSession != null) return peripheralFlow.value
        connectInFlight.incrementAndGet()
        return try {
            synchronized(connectLock) {
                if (wiredSession != null) return@synchronized peripheralFlow.value
                connectPeripheralSerialized(appContext, targetAddress)
            }
        } finally {
            connectInFlight.decrementAndGet()
        }
    }

    private fun connectPeripheralSerialized(
        appContext: Context,
        targetAddress: String?,
    ): PeripheralStatusSnapshot {
        val target = targetAddress?.trim()?.takeIf { it.isNotEmpty() }
        val connectEpoch = disconnectEpoch.get()
        // 免口令：空口令时 BleHidClient 发裸 `hello`，固件只在 SMP 加密的主人链路上接受。
        val coordinator = BleHogpCoordinator(
            policy = hogpPolicy,
            isHidInputMounted = { hidInputMountedChecker?.invoke() ?: BleHogpCoordinator.isPeripheralInputDeviceMounted() },
            nudgeHidHost = {
                val dev = runCatching {
                    val disc = BleDeviceDiscovery(appContext)
                    target?.let { disc.resolveDevice(it) }
                        ?: disc.resolveLastDevice()
                        ?: disc.bondedCandidates().firstOrNull()
                }.getOrNull()
                BleHogpCoordinator.bestEffortNudgeHidHost(appContext, dev)
            },
            shouldContinue = { disconnectEpoch.get() == connectEpoch },
        )
        if (checkHasBondedPeripheral(appContext)) coordinator.yieldForSystemHogpBeforeGatt()
        if (disconnectEpoch.get() != connectEpoch) return peripheralFlow.value
        val initial = openSingleGattSession(appContext, coordinator, target, connectEpoch)
        if (disconnectEpoch.get() != connectEpoch) return peripheralFlow.value
        if (!initial.connected || initial.hidReady || initial.mode == HidMode.USB_ABS) {
            return initial
        }
        val recovered = coordinator.recoverSplitBrainIfNeeded(
            initial = initial,
            pollCurrentSnapshot = {
                val liveClient = synchronized(lock) { activeClient() }
                if (liveClient?.connected == true) {
                    updatePeripheral { cur -> mergeRefreshedSnapshot(cur, buildConnectedPeripheralSnapshot(liveClient)) }
                } else {
                    peripheralFlow.value
                }
            },
            releaseGattSession = { synchronized(lock) { closeSessionLocked() } },
            reconnectGattSession = { openSingleGattSession(appContext, coordinator, target, connectEpoch) },
        )
        return synchronized(lock) {
            if (disconnectEpoch.get() != connectEpoch) peripheralFlow.value else updatePeripheral { recovered }
        }
    }

    internal fun statusJsonHandler(source: BleGattTransport): (String) -> Unit = { rawJson ->
        if (transport === source) applyLiveStatusJson(rawJson)
    }

    internal fun beforeReconnectHook(
        appContext: Context,
        coordinator: BleHogpCoordinator,
    ): (BluetoothDevice) -> Unit = { dev ->
        BleHogpCoordinator.bestEffortNudgeHidHost(appContext, dev)
        coordinator.yieldForSystemHogpBeforeGatt()
    }

    internal fun shouldRetryConnectAfterRefresh(
        refreshed: PeripheralStatusSnapshot,
        otaInProgress: Boolean,
    ): Boolean = !refreshed.hidReady && refreshed.mode != HidMode.USB_ABS && !otaInProgress

    private fun openSingleGattSession(
        appContext: Context,
        coordinator: BleHogpCoordinator,
        targetAddress: String? = null,
        connectEpoch: Long = disconnectEpoch.get(),
    ): PeripheralStatusSnapshot = synchronized(lock) {
        if (disconnectEpoch.get() != connectEpoch) return@synchronized peripheralFlow.value
        closeSessionLocked()
        val newTransport = BleGattTransport(appContext)
        newTransport.smpSettleDelayProvider = { coordinator.smpSettleDelayMs() }
        newTransport.onAudioPacket = { packet -> voiceRuntime?.onBleAudioPacket(packet) }
        newTransport.onStatusJson = statusJsonHandler(newTransport)
        newTransport.onControlEvent = { event ->
            if (transport === newTransport) handlePeripheralControlEvent(event)
        }
        val discovery = BleDeviceDiscovery(appContext)
        val targetDevice = targetAddress?.let { discovery.resolveDevice(it) }
        var created: BleBridgeSession? = null
        val newSession = BleBridgeSession(
            transport = newTransport,
            discovery = discovery,
            reconnectDelayMs = com.obot.app.bridge.BleControlGatt.RECONNECT_DELAY_MS,
            resolveReconnectDevice = {
                targetAddress?.let { discovery.resolveDevice(it) } ?: discovery.resolveLastDevice()
            },
            connectTransport = { device ->
                val override = peripheralGattConnectOverride
                if (override != null) override(newTransport, device) else newTransport.connect(device)
            },
            beforeReconnectAttempt = beforeReconnectHook(appContext, coordinator),
            onStateChanged = { state -> created?.let { handleLinkTransition(it, state) } },
            heartbeatIntervalMs = com.obot.app.bridge.BleControlGatt.HEARTBEAT_INTERVAL_MS,
            reconnectDelayForAttempt = { attempt ->
                sessionReconnectDelayForAttempt(
                    attempt = attempt,
                    defaultDelayMs = com.obot.app.bridge.BleControlGatt.RECONNECT_DELAY_MS,
                    tracker = connectFailureTracker,
                )
            },
            onConnectFailure = { failure -> connectFailureTracker.onConnectFailure(failure) },
            onConnectSuccess = { connectFailureTracker.onConnectSuccess() },
            onReconnectAttemptFailed = { message -> updatePeripheral { it.copy(lastError = message) } },
        )
        created = newSession
        val connectOutcome = try {
            val connected = if (targetDevice != null) {
                newSession.connect(targetDevice)
            } else if (targetAddress != null) {
                connectFailureTracker.onConnectFailure(null)
                false
            } else {
                newSession.connect()
            }
            if (connected) {
                null
            } else {
                peripheralConnectErrorMessage(targetAddress, newSession.lastConnectError)
            }
        } catch (e: SecurityException) {
            connectFailureTracker.onManualDisconnect()
            Log.w(TAG, "connectPeripheral missing bluetooth permission: ${e.message}")
            "缺少蓝牙连接权限，请在系统设置授予附近设备权限"
        } catch (e: HidLinkException) {
            connectFailureTracker.onManualDisconnect()
            Log.w(TAG, "connectPeripheral link error: ${e.message}")
            "外设鉴权或通信失败：${e.message}"
        } catch (e: Exception) {
            connectFailureTracker.onManualDisconnect()
            Log.w(TAG, "connectPeripheral failed: ${e.message}")
            "外设连接失败：${e.message}"
        }
        if (disconnectEpoch.get() != connectEpoch) {
            newSession.close()
            return@synchronized peripheralFlow.value
        }
        if (connectOutcome != null) {
            newSession.close()
            return@synchronized updatePeripheral {
                connectFailedPeripheralSnapshot(it, connectOutcome)
            }
        }
        cancelBackgroundReconnectLocked()
        bindConnectedSessionLocked(appContext, newSession, newTransport)
    }

    fun selectWakeWord(wordId: String): Boolean {
        val client = activeClient() ?: return false
        val ok = runCatching { client.wakeSet(wordId) }.getOrDefault(false)
        if (ok) {
            updatePeripheral { it.copy(activeWakeWord = wordId, lastError = null) }
        } else {
            updatePeripheral { it.copy(lastError = "切换唤醒词失败：$wordId") }
        }
        return ok
    }

    /** 把当前收音源策略同步给固件（强制手机麦 `p` / 自动跟随 `a`）。 */
    fun syncVoiceSourceMode(mode: VoiceSourceMode) {
        voiceRuntime?.syncVoiceSourceMode(mode)
    }

    private fun resolveVoiceSourceMode(store: LocalAgentStore): VoiceSourceMode =
        voiceSourceModeResolver?.invoke() ?: store.loadConfig().voiceSourceMode

    /** 通过聊天框底部麦克风或悬浮胶囊主动通知外置 ESP32 开启免唤醒收音窗（追问态保留上下文，绝不接管手机内置麦克风）。 */
    fun triggerManualVoiceListen(
        context: Context,
        store: LocalAgentStore,
        onCaptureStarted: ((Long) -> Unit)? = null,
        onStatus: ((String) -> Unit)? = null,
    ): Boolean {
        if (runCatching { store.loadConfig().minimalMode }.getOrDefault(false)) return false
        val peripheral = peripheralFlow.value
        val mode = runCatching { store.loadConfig().voiceSourceMode }.getOrDefault(VoiceSourceMode.AUTO)
        val phoneAvailable = VoiceRoutingPolicy.usePhoneMic(mode, peripheral.connected, peripheral.micState)
        if (!peripheral.connected && !phoneAvailable) return false
        if (sessionFlow.value.speaking || sessionFlow.value.phase == CapsulePhase.SPEAKING) {
            stopSpeaking()
        }
        val runtime = ensureVoiceRuntime(context.applicationContext, store, uiObserver = onStatus)
        val snap = sessionFlow.value
        val question = snap.pendingQuestion
        // 语音重开同样受不可逆确认 TTL 约束（t0112 f0011）：过期不重开收音。
        if (irreversibleConfirmationExpired(snap)) {
            expireIrreversibleConfirmation()
            return false
        }
        return if (snap.phase == CapsulePhase.ASKING && !question.isNullOrBlank()) {
            val baseGoal = snap.activeGoal.ifBlank { snap.displayGoal }
            runCatching { runtime.reopenFollowUpListen(baseGoal, question, onCaptureStarted) }.getOrDefault(false)
        } else {
            runCatching { runtime.openManualVoiceListen(onCaptureStarted) }.getOrDefault(false)
        }
    }

    /** 清空全部任务对话记录并同步刷新界面流，保留配置、密钥与用户记忆。 */
    fun clearTaskHistory(store: LocalAgentStore) {
        store.clearRecords()
        sessionFlow.update { current ->
            if (current.phase == CapsulePhase.RUNNING) current else LiveSessionState()
        }
        recordVersionFlow.value = recordVersionFlow.value + 1
    }

    /** 应用私有目录中的运行日志与逐步截图留存，按用户配置的容量上限滚动裁剪。 */
    internal fun runtimeLogStore(context: Context, agentStore: LocalAgentStore): RuntimeLogStore {
        val root = File(context.applicationContext.filesDir, RuntimeLogStore.DIRECTORY)
        synchronized(lock) {
            runtimeLogs?.let { existing -> if (existing.root == root) return existing }
            return RuntimeLogStore(
                root = root,
                quotaBytes = { agentStore.loadConfig().runtimeLogQuotaMb.toLong() * RuntimeLogStore.MB },
            ).also { runtimeLogs = it }
        }
    }

    fun clearRuntimeLogs(context: Context, store: LocalAgentStore) {
        runtimeLogStore(context, store).clearAll()
    }

    internal fun clearRuntimeLogsForApi(context: Context, store: LocalAgentStore): Boolean? {
        // 清空日志不可中途打断：领取带本地停态的原子 lease 且不参与急停强制清槽，
        // 避免清槽后旧清空与新动作并发；释放后新动作才可占槽（t0229）。
        val lease = synchronized(executionLock) {
            if (isExecutionBusy()) return null
            acquireAtomicExecutionLocked(resetStop = true, interruptible = false)
        }
        return try {
            if (lease.stop.isStopped()) false else {
                clearRuntimeLogs(context, store)
                true
            }
        } catch (error: Exception) {
            false
        } finally {
            releaseAtomicExecutionLease(lease)
        }
    }

    /** 后续开放 API（t0125）只读查询入口。 */
    internal fun runtimeLogReader(context: Context, store: LocalAgentStore): RuntimeLogReader =
        runtimeLogStore(context, store)

    /** 开放 API 异步任务：同步抢占全机执行槽，终态回调一次。 */
    internal fun startGoalForApi(
        context: Context,
        goal: String,
        store: LocalAgentStore,
        displayGoal: String = goal,
        onFinished: (RunResult) -> Unit,
    ): Boolean {
        ensureInitialized()
        val appContext = context.applicationContext
        val config = store.loadConfig()
        if (config.validationError() != null) return false
        synchronized(executionLock) {
            if (otaRunning.get() || taskRunning.get() || atomicRunning.get()) return false
            taskRunning.set(true)
        }
        scope.launch {
            val result = try {
                runManagedGoal(
                    appContext = appContext,
                    goal = goal,
                    store = store,
                    onStatus = {},
                    notifyVoiceFollowUp = false,
                    reportTerminalOnStatus = false,
                    source = TaskRecord.SOURCE_TYPED,
                    displayGoal = displayGoal,
                    presetExecutionClaim = true,
                )
            } catch (error: Exception) {
                Log.w(TAG, "open api task failed: ${error.message}")
                RunResult(
                    LocalAgentRuntime.STATUS_BLOCKED_EXECUTION,
                    0,
                    blockedReason = error.message ?: error.javaClass.simpleName,
                )
            }
            runCatching { onFinished(result) }
        }
        return true
    }

    /** 开放 API 追问续跑：与聊天框、语音续答共享同一上下文合并语义。 */
    /** 不可逆确认过期（t0112 f0006/f0011）：ASKING 且问题为不可逆确认、已逾 TTL。 */
    private fun irreversibleConfirmationExpired(snap: LiveSessionState): Boolean =
        snap.phase == CapsulePhase.ASKING &&
            IrreversibleActionGate.isIrreversibleConfirmationQuestion(snap.pendingQuestion) &&
            IrreversibleActionGate.isConfirmationExpired(snap.pendingQuestionAtMs, System.currentTimeMillis())

    /** 供控制器区分过期终态化与忙碌拒绝（t0112 f0012）：墓碑已置或当前 ASKING 已过期即真。 */
    internal fun wasIrreversibleConfirmationExpired(): Boolean {
        val snap = sessionFlow.value
        return snap.irreversibleExpired || irreversibleConfirmationExpired(snap)
    }

    private fun expireIrreversibleConfirmation() {
        sessionFlow.value = LiveSessionState(
            phase = CapsulePhase.HANDOFF,
            stepText = "不可逆操作确认已过期，任务已终止",
            irreversibleExpired = true,
        )
    }

    internal fun submitFollowUpForApi(
        context: Context,
        answer: String,
        store: LocalAgentStore,
        onFinished: (RunResult) -> Unit,
    ): Boolean {
        val snap = sessionFlow.value
        val cleanAnswer = answer.trim()
        if (cleanAnswer.isEmpty()) return false
        if (snap.irreversibleExpired) return false
        // 不可逆确认过期（t0112 f0006/f0011）：迟到回答不再授权，置过期墓碑并拒绝续跑。
        if (irreversibleConfirmationExpired(snap)) {
            expireIrreversibleConfirmation()
            return false
        }
        voiceRuntime?.cancelAll()
        val combinedGoal = if (snap.phase == CapsulePhase.ASKING && !snap.pendingQuestion.isNullOrBlank()) {
            val base = snap.activeGoal.ifBlank { snap.displayGoal }
            "$base\n（上一步向用户确认：${snap.pendingQuestion}；用户补充回答：$cleanAnswer）"
        } else {
            cleanAnswer
        }
        return startGoalForApi(
            context = context,
            goal = combinedGoal,
            store = store,
            displayGoal = cleanAnswer,
            onFinished = onFinished,
        )
    }

    /** 开放 API 原子操作：与本地任务共用全机执行槽，动作统一走 PeripheralActuator 外设边界。 */
    internal fun executeAtomicAction(
        action: AgentAction,
        riskGuardEnabled: Boolean,
        observedSignature: String? = null,
        launch: ((String, HardStopController) -> LaunchOutcome)? = null,
        resetStop: Boolean = true,
    ): ExecutionResult {
        ensureInitialized()
        val lease = synchronized(executionLock) {
            if (otaRunning.get() || taskRunning.get() || atomicRunning.get()) {
                return ExecutionResult(
                    ok = false,
                    reason = "已有任务或原子操作在执行，请先等待或停止",
                    error = ActionError(ActionErrorCode.BUSY, "已有任务或原子操作在执行，请先等待或停止", retryable = true),
                )
            }
            // 批次后续步不得在已急停态下重新占槽执行，避免急停与替换动作之间的窗口。
            if (!resetStop && AgentStopHub.controller().isStopped()) {
                return ExecutionResult(
                    ok = false,
                    reason = "已停止",
                    error = ActionError(ActionErrorCode.EXECUTION_ABORTED, "已停止", retryable = false),
                )
            }
            // 领取槽、reset 全局停态（新执行代次）与注册本地急停回调在同一临界区完成，
            // 与 hardStop 互斥；每次原子执行持有独立本地停态，新动作 reset 不会复活旧动作。
            acquireAtomicExecutionLocked(resetStop = resetStop, interruptible = true)
        }
        val stop = lease.stop
        try {
            val appContext = lastAppContext
            val scopeMode = scopeModeProvider?.invoke() ?: appContext?.let {
                runCatching { LocalAgentStore(it, AndroidKeystoreSecretStore(it)).loadConfig().scopeMode }.getOrDefault(AgentScopeMode.DAILY)
            } ?: AgentScopeMode.DAILY
            val service = ObotAccessibilityService.instance
            evaluateAtomicGuards(action, riskGuardEnabled, service, appContext, scopeMode)?.let { blocked ->
                return blocked
            }
            val actuator = PeripheralActuator(
                clientProvider = { activeClient() },
                pointerProvider = { pointerExecutor },
                textRouterProvider = { textRouter },
                launcher = if (launch != null) {
                    { target -> launch(target, stop) }
                } else {
                    { target ->
                        if (appContext == null) {
                            LaunchOutcome.Failed("应用上下文不可用，无法启动目标")
                        } else {
                            launchTarget(
                                context = appContext,
                                target = target,
                                scopeMode = scopeMode,
                                foregroundProvider = { currentForegroundPackage() },
                                stop = stop,
                            )
                        }
                    }
                },
                stop = stop,
                volumeStepper = { up -> stepMediaVolume(appContext, up) },
                // 原子 wait 复用同一自适应语义：应用窗内容变化即提前结束，急停立即中断。
                uiSignatureProvider = service?.let { svc ->
                    {
                        AccessibilityUiObserver(
                            serviceProvider = { svc },
                            packageAllowed = { pkg -> AgentPackages.isPackageAllowed(pkg, scopeMode) },
                        ).contentSignature()
                    }
                },
            )
            // 极简操控同样进入悬浮运行态：保存先前会话态并发布 RUNNING（停止后残留的 STOPPED
            // 亦重新发布，使新动作期间仍可点「停止」），结束恢复先前态；期间被停止则保留 STOPPED。
            val previousSession = sessionFlow.value
            val publishedAtomicCapsule = previousSession.phase != CapsulePhase.RUNNING
            if (publishedAtomicCapsule) {
                sessionFlow.update {
                    it.copy(phase = CapsulePhase.RUNNING, stepText = "正在执行操控")
                }
            }
            return try {
                if (observedSignature != null) {
                    val live = AccessibilityUiObserver(
                        serviceProvider = { service },
                        protectedFieldsAllowed = { !riskGuardEnabled },
                    ).observeIndexed()?.referenceSignature()
                    if (live != observedSignature) {
                        val reason = "页面内容已变化，请重新观测后再点击"
                        return ExecutionResult(false, reason, error = ActionError(ActionErrorCode.STALE_TARGET, reason))
                    }
                }
                actuator.execute(action)
            } finally {
                if (publishedAtomicCapsule) {
                    sessionFlow.update { current ->
                        if (current.phase == CapsulePhase.RUNNING) previousSession else current
                    }
                }
            }
        } finally {
            releaseAtomicExecutionLease(lease)
        }
    }

    private fun evaluateAtomicGuards(
        action: AgentAction,
        riskGuardEnabled: Boolean,
        service: ObotAccessibilityService?,
        appContext: Context?,
        scopeMode: AgentScopeMode,
    ): ExecutionResult? {
        val snapshot = service?.let {
            AccessibilityUiObserver(
                serviceProvider = { it },
                secureFrameProvider = { it.isLastCaptureSecure() },
                packageAllowed = { pkg -> AgentPackages.isPackageAllowed(pkg, scopeMode) },
                protectedFieldsAllowed = { !riskGuardEnabled },
            ).snapshot()
        }
        val resolveLaunchPackage: (String) -> String? = { target ->
            if (LaunchUriPolicy.isUriLike(target)) {
                target
            } else {
                appContext?.let { ctx -> InstalledAppResolver.resolvePackage(ctx, target) } ?: target
            }
        }
        val guardReason = AtomicGuardPolicy.evaluate(action, riskGuardEnabled, snapshot, resolveLaunchPackage)
        if (guardReason != null) {
            return ExecutionResult(
                ok = false,
                reason = "风险拦截：$guardReason",
                error = ActionError(ActionErrorCode.RISK_BLOCKED, "风险拦截：$guardReason", retryable = false),
            )
        }
        if (snapshot != null && riskGuardEnabled &&
            AgentPackages.isSelfPackage(snapshot.foregroundPackage) &&
            !ActionGuardrailState.isAllowedOnSelfApp(action, resolveLaunchPackage)
        ) {
            return ExecutionResult(
                ok = false,
                reason = "风险拦截：禁止对助手自身界面执行原子操作",
                error = ActionError(
                    ActionErrorCode.RISK_BLOCKED,
                    "风险拦截：禁止对助手自身界面执行原子操作",
                    retryable = false,
                ),
            )
        }
        // 开发测试模式的包名围栏独立于风险开关继续生效（非锁屏下允许安全逃逸退出以免死锁）。
        if (snapshot != null && !riskGuardEnabled && scopeMode == AgentScopeMode.DEV_TEST && !snapshot.locked &&
            !AgentPackages.isPackageAllowed(snapshot.foregroundPackage, scopeMode) &&
            !AtomicGuardPolicy.isSafeEscapeAction(action, snapshot, resolveLaunchPackage)
        ) {
            return ExecutionResult(
                ok = false,
                reason = "开发测试模式仅允许测试靶场与系统界面：${snapshot.foregroundPackage}",
                error = ActionError(
                    ActionErrorCode.RISK_BLOCKED,
                    "开发测试模式仅允许测试靶场与系统界面：${snapshot.foregroundPackage}",
                    retryable = false,
                ),
            )
        }
        return null
    }

    /** 当前无障碍前台包名；服务未就绪或窗口不可读时返回 null。 */
    internal fun currentForegroundPackage(): String? {
        val service = ObotAccessibilityService.instance ?: return null
        return runCatching {
            AccessibilityUiObserver(serviceProvider = { service }, transitionRetries = 0)
                .snapshot()
                .foregroundPackage
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    internal fun captureObservation(includeScreenshot: Boolean, allowProtectedFields: Boolean): HostObservation {
        val service = ObotAccessibilityService.instance
            ?: return HostObservation(error = "无障碍服务未就绪")
        val metrics = service.resources.displayMetrics
        val observer = AccessibilityUiObserver(
            serviceProvider = { service },
            secureFrameProvider = { service.isLastCaptureSecure() },
            protectedFieldsAllowed = { allowProtectedFields },
        )
        val indexed = observer.observeIndexed()
            ?: return HostObservation(error = "当前无可读应用窗口")
        var screenshotBase64: String? = null
        var screenshotError: String? = null
        var width = 0
        var height = 0
        // 独立布尔状态：经 observer.snapshot() 消费 secureFrameProvider（包名作用域由服务侧判定），
        // 不请求截图时取该值，本次截图命中受保护窗口时置真，成功捕获清零。
        var secureFrame = observer.snapshot().secureFrame
        if (includeScreenshot) {
            when (val shot = service.captureOnDemandShot()) {
                is CaptureShotResult.Success -> {
                    screenshotBase64 = shot.jpegBase64
                    width = shot.width
                    height = shot.height
                    secureFrame = false
                }
                CaptureShotResult.RateLimited -> screenshotError = "截图被系统限频，请稍后重试"
                is CaptureShotResult.SecureBlocked -> {
                    screenshotError = "受保护窗口禁止截图"
                    secureFrame = true
                }
                is CaptureShotResult.Failed -> screenshotError = shot.reason
            }
        }
        return HostObservation(
            ok = true,
            foregroundPackage = indexed.foregroundPackage,
            locked = service.isDeviceLocked(),
            secureFrame = secureFrame,
            passwordField = indexed.elements.any { it.password },
            elementsText = indexed.formattedText,
            elementCount = indexed.elements.size,
            screenshotBase64 = screenshotBase64,
            screenshotError = screenshotError,
            width = width.takeIf { it > 0 } ?: metrics.widthPixels,
            height = height.takeIf { it > 0 } ?: metrics.heightPixels,
            contentSignature = indexed.referenceSignature(),
        )
    }

    internal fun speakText(context: Context, text: String, store: LocalAgentStore): Boolean =
        ensureVoiceRuntime(context.applicationContext, store).speech.speak(text)

    fun startGoal(
        context: Context,
        goal: String,
        store: LocalAgentStore,
        source: String = TaskRecord.SOURCE_TYPED,
        wakeWord: String = "",
        displayGoal: String = goal,
        onStatus: (String) -> Unit = {},
    ) {
        val appContext = context.applicationContext
        scope.launch {
            runManagedGoal(
                appContext = appContext,
                goal = goal,
                store = store,
                onStatus = onStatus,
                notifyVoiceFollowUp = true,
                reportTerminalOnStatus = true,
                source = source,
                wakeWord = wakeWord,
                displayGoal = displayGoal,
            )
        }
    }

    /** 在聊天框打字回复 AI 的模糊追问（与外设语音续答共享上下文合并逻辑）。 */
    fun submitTypedFollowUp(
        context: Context,
        answer: String,
        store: LocalAgentStore,
        onStatus: (String) -> Unit = {},
    ) {
        val snap = sessionFlow.value
        val cleanAnswer = answer.trim()
        if (cleanAnswer.isEmpty()) return
        if (snap.irreversibleExpired) {
            onStatus("不可逆操作确认已过期，任务已终止")
            return
        }
        // 不可逆确认过期（t0112 f0006/f0011）：迟到回答不再授权，置墓碑终止。
        if (irreversibleConfirmationExpired(snap)) {
            expireIrreversibleConfirmation()
            onStatus("不可逆操作确认已过期，任务已终止")
            return
        }
        voiceRuntime?.cancelAll()
        val combinedGoal = if (snap.phase == CapsulePhase.ASKING && !snap.pendingQuestion.isNullOrBlank()) {
            val base = snap.activeGoal.ifBlank { snap.displayGoal }
            "$base\n（上一步向用户确认：${snap.pendingQuestion}；用户补充回答：$cleanAnswer）"
        } else {
            cleanAnswer
        }
        startGoal(
            context = context,
            goal = combinedGoal,
            store = store,
            source = TaskRecord.SOURCE_TYPED,
            displayGoal = cleanAnswer,
            onStatus = onStatus,
        )
    }

    /** 从边缘悬浮胶囊或聊天卡片恢复急停/高风险人工处理后的后续执行。 */
    fun resumeAfterStopOrHandoff(
        context: Context,
        store: LocalAgentStore,
        afterManualHandoff: Boolean,
        onStatus: (String) -> Unit = {},
    ) {
        val snap = sessionFlow.value
        val baseGoal = snap.activeGoal.ifBlank { snap.displayGoal }.trim()
        if (baseGoal.isEmpty()) {
            dismissSessionOverlay()
            return
        }
        val resumedGoal = if (afterManualHandoff) {
            "$baseGoal\n（本人已在当前页面完成验证或确认操作，请核对当前画面并完成剩余收尾）"
        } else {
            baseGoal
        }
        val display = if (afterManualHandoff) "已完成人工操作，继续收尾" else "继续：${snap.displayGoal.ifBlank { baseGoal }}"
        startGoal(
            context = context,
            goal = resumedGoal,
            store = store,
            source = TaskRecord.SOURCE_TYPED,
            displayGoal = display,
            onStatus = onStatus,
        )
    }

    fun hardStop(): Long {
        ensureInitialized()
        otaCancelled.set(true)
        voiceRuntime?.notifyTaskRunning(false)
        // 触发全局停态与清空可强制释放的原子槽在同一 executionLock 临界区完成，
        // 与原子领取/reset/注册回调互斥：不存在「领取槽后尚未注册回调被急停清槽，
        // 旧动作随后 reset 复活并清除替换动作注册」的竞态窗口（t0229）。
        return synchronized(executionLock) {
            val elapsed = AgentStopHub.hardStop()
            if (activeAtomicClaim != 0L && activeAtomicClaimInterruptible) {
                activeAtomicClaim = 0L
                activeAtomicClaimInterruptible = false
                atomicRunning.set(false)
            }
            elapsed
        }
    }

    /**
     * 后台剪贴板聚焦读取等需要全局执行互斥的短操作（t0230）：与任务/原子动作共用宿主执行槽，
     * 忙碌返回 null；急停触发本地 [HardStopController] 令操作快速中止，但槽位须等操作清理返回后
     * 才释放（不提前清槽，避免瞬态聚焦窗尚未关闭时新动作并发启动）。
     */
    internal fun <T : Any> withAtomicExecutionSlot(block: (HardStopController) -> T): T? {
        ensureInitialized()
        val lease = synchronized(executionLock) {
            if (otaRunning.get() || taskRunning.get() || atomicRunning.get()) return null
            acquireAtomicExecutionLocked(resetStop = true, interruptible = false)
        }
        return try {
            block(lease.stop)
        } finally {
            releaseAtomicExecutionLease(lease)
        }
    }

    /** 切入极简模式时立即终止在途收音、ASR 与播报；切回全功能不自动重开。 */
    internal fun onMinimalModeChanged(enabled: Boolean) {
        if (enabled) voiceRuntime?.cancelAll()
    }

    /** 外设主动事件：BOOT 短按开麦请求在端侧按需短时开启手机麦，急停事件立即中止任务与播报。 */
    internal fun handlePeripheralControlEvent(event: com.obot.app.bridge.PeripheralControlEvent) {
        val ctx = lastAppContext ?: return
        val store = peripheralEventStoreFactory(ctx)
        runCatching { ensureVoiceRuntime(ctx, store).onPeripheralEvent(event) }
            .onFailure { err ->
                Log.w(TAG, "peripheral event ${event.name} failed: ${err.message}")
                if (event == com.obot.app.bridge.PeripheralControlEvent.BUTTON_STOP) hardStop()
            }
    }

    internal val otaCoordinator = OtaUpgradeCoordinator(
        otaFlow = otaFlow,
        otaRunning = otaRunning,
        otaCancelled = otaCancelled,
        executionLock = executionLock,
        taskRunning = taskRunning,
        atomicRunning = atomicRunning,
        scope = scope,
        updatePeripheral = { transform -> updatePeripheral(transform) },
        peripheralBoardProfile = { peripheralFlow.value.boardProfile },
        appContextProvider = { lastAppContext },
        createTransport = { context -> createLiveOtaTransport(context) },
    )

    private fun ensureLivePeripheralControl(appContext: Context) {
        val current = activeClient()
        if (current != null && current.connected) {
            if (runCatching { current.connect() }.isSuccess) {
                return
            }
        }
        if (runCatching { checkHasBondedPeripheral(appContext) }.getOrDefault(false)) {
            connectPeripheral(appContext)
        }
    }

    private fun createLiveOtaTransport(appContext: Context): OtaTransport {
        ensureLivePeripheralControl(appContext)
        return object : OtaTransport {
            override fun isConnected(): Boolean = activeClient()?.connected == true

            override fun maxChunkPayloadBytes(): Int =
                transport?.otaMaxPayloadBytes() ?: BleOtaGatt.MAX_CHUNK_PAYLOAD

            override fun sendControl(command: String): String {
                val client = activeClient() ?: throw HidLinkException("外设未连接")
                if (command.startsWith("ota_begin ")) {
                    transport?.drainOtaNotifications()
                }
                if (command == "ota_end") {
                    val currentSession = session
                    val prevAutoReconnect = currentSession?.autoReconnectEnabled ?: true
                    currentSession?.autoReconnectEnabled = false
                    return try {
                        client.send(command)
                    } catch (error: Exception) {
                        currentSession?.autoReconnectEnabled = prevAutoReconnect
                        throw error
                    }
                }
                return client.send(command)
            }

            override fun writeDataChunk(packet: ByteArray, withResponse: Boolean) {
                val tx = transport ?: throw HidLinkException("GATT 链路未连接")
                tx.writeOtaChunk(packet, withResponse)
            }

            override fun flushAck(
                expectedTotal: Int,
                windowAckExpected: Boolean,
                timeoutMs: Long,
            ): String {
                val tx = transport ?: throw HidLinkException("GATT 链路未连接")
                return tx.pollOtaNotify(timeoutMs)
            }

            override fun waitRebootAndReconnect(timeoutMs: Long): Boolean {
                val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
                Thread.sleep(350L)
                synchronized(lock) { closeSessionLocked() }
                Thread.sleep(1500L)
                while (android.os.SystemClock.elapsedRealtime() < deadline) {
                    if (otaCancelled.get()) return false
                    val snap = connectPeripheral(appContext)
                    if (snap.connected && activeClient()?.connected == true) {
                        return true
                    }
                    Thread.sleep(1000L)
                }
                return false
            }
        }
    }

    fun selectOtaFirmware(fileName: String, input: java.io.InputStream): Result<ValidatedOtaImage> =
        otaCoordinator.selectOtaFirmware(fileName, input)

    fun reportOtaSelectionError(reason: String) = otaCoordinator.reportOtaSelectionError(reason)

    fun abortOtaUpgrade() = otaCoordinator.abortOtaUpgrade()

    fun refreshBundledFirmware(context: Context) = otaCoordinator.refreshBundledFirmware(context)

    internal fun installTestBundledFirmwareSource(source: BundledFirmwareSource) =
        otaCoordinator.installTestBundledFirmwareSource(source)

    internal fun installTestBundledFirmware(manifestJson: String, imageBytes: ByteArray) =
        otaCoordinator.installTestBundledFirmware(manifestJson, imageBytes)

    internal fun installTestBundledFirmware(manifests: BundledFirmwareManifests, imageBytes: ByteArray) =
        otaCoordinator.installTestBundledFirmware(manifests, imageBytes)

    fun startBundledOtaUpgrade(
        context: Context,
        windowBytes: Int = BleOtaGatt.DEFAULT_WINDOW_BYTES,
        useWriteWithoutResponse: Boolean = true,
    ): Boolean = otaCoordinator.startBundledOtaUpgrade(context, windowBytes, useWriteWithoutResponse)

    fun startOtaUpgrade(
        context: Context,
        windowBytes: Int = BleOtaGatt.DEFAULT_WINDOW_BYTES,
        useWriteWithoutResponse: Boolean = true,
    ): Boolean = otaCoordinator.startOtaUpgrade(context, windowBytes, useWriteWithoutResponse)

    internal fun runOtaUpgradeBlocking(
        appContext: Context,
        image: ValidatedOtaImage,
        windowBytes: Int = BleOtaGatt.DEFAULT_WINDOW_BYTES,
        useWriteWithoutResponse: Boolean = true,
        expectedBoardProfile: String? = null,
    ): OtaUpgradeOutcome = otaCoordinator.runOtaUpgradeBlocking(
        appContext, image, windowBytes, useWriteWithoutResponse, expectedBoardProfile,
    )

    internal fun installTestOtaTransport(factory: ((Context) -> OtaTransport)?) =
        otaCoordinator.installTestOtaTransport(factory)

    /** 测试接缝：注入 USB 端点来源，避免单测触达真实 UsbManager。 */
    internal fun installTestWiredEndpointSource(source: WiredEndpointSource?) {
        wiredEndpointSource = source
    }

    fun disconnectPeripheral(context: Context? = null) = teardownPeripheralLink(
        context?.applicationContext ?: lastAppContext,
        PeripheralStatusSnapshot(connected = false, linkSummary = "外设已断开"),
    )

    fun unpairPeripheral(): Boolean =
        runUnpair(lastAppContext, targetAddress = null, allowOfflineClear = false).clearedLocalBond

    fun unpairBoard(context: Context, targetAddress: String? = null): PeripheralUnpairOutcome {
        lastAppContext = context.applicationContext
        return runUnpair(context.applicationContext, targetAddress, allowOfflineClear = true)
    }

    private fun runUnpair(
        appContext: Context?,
        targetAddress: String?,
        allowOfflineClear: Boolean,
    ): PeripheralUnpairOutcome = PeripheralUnpairCoordinator.unpair(
        appContext = appContext,
        targetAddress = targetAddress,
        boardId = peripheralFlow.value.boardId,
        activeClient = activeClient(),
        activeAddress = peripheralFlow.value.deviceAddress,
        allowOfflineClear = allowOfflineClear,
        onFailure = { err -> updatePeripheral { it.copy(lastError = err) } },
        onTeardown = { snap -> teardownPeripheralLink(appContext, snap) },
    )

    private fun teardownPeripheralLink(appContext: Context?, snapshot: PeripheralStatusSnapshot) {
        disconnectEpoch.incrementAndGet()
        voiceRuntime?.cancelAll()
        synchronized(lock) {
            if (wiredSession != null) sessionCoordinator.usbManuallyDisconnected = true
            cancelBackgroundReconnectLocked()
            appContext?.let { AutoRecoveryPreferences.markPeripheralManuallyDisconnected(it) }
            closeWiredLocked()
            closeSessionLocked()
            connectFailureTracker.onManualDisconnect()
            updatePeripheral { snapshot }
        }
    }

    fun refreshPeripheralRssi(): Boolean = transport?.readRemoteRssi() == true

    /**
     * 在应用回到前台、无障碍服务绑定或亮屏/开机时，若用户此前配对并启用过自动重连，
     * 立即在后台触发一次低功耗无感重连（并在失败后进入有界指数退避）。
     */
    // ---- 系统能力委托（实现见 DeviceCapabilityService，t0198） ----

    internal fun copyMediaBounded(input: InputStream, out: java.io.OutputStream, maxBytes: Long) = com.obot.app.device.DeviceCapabilityService.copyMediaBounded(input, out, maxBytes)

    internal fun uploadMedia(context: Context, input: InputStream, declaredBytes: Long, contentType: String?, fileName: String?,) = com.obot.app.device.DeviceCapabilityService.uploadMedia(context, input, declaredBytes, contentType, fileName)

    internal fun listMedia(context: Context, limit: Int) = com.obot.app.device.DeviceCapabilityService.listMedia(context, limit)

    internal fun downloadMedia(context: Context, mediaId: Long,) = com.obot.app.device.DeviceCapabilityService.downloadMedia(context, mediaId)

    internal fun deleteMedia(context: Context, mediaId: Long) = com.obot.app.device.DeviceCapabilityService.deleteMedia(context, mediaId)

    internal fun copyFileBounded(input: InputStream, out: java.io.OutputStream, maxBytes: Long, idleTimeoutMs: Long, totalTimeoutMs: Long, nanoTime: () -> Long = System::nanoTime,) = com.obot.app.device.DeviceCapabilityService.copyFileBounded(input, out, maxBytes, idleTimeoutMs, totalTimeoutMs, nanoTime)

    internal fun sanitizeFileMime(contentType: String?) = com.obot.app.device.DeviceCapabilityService.sanitizeFileMime(contentType)

    internal fun uploadFile(context: Context, input: InputStream, declaredBytes: Long, contentType: String?, fileName: String?, idleTimeoutMs: Long = com.obot.app.device.DeviceCapabilityService.FILE_IDLE_TIMEOUT_MS, totalTimeoutMs: Long = com.obot.app.device.DeviceCapabilityService.FILE_TOTAL_TIMEOUT_MS,) = com.obot.app.device.DeviceCapabilityService.uploadFile(context, input, declaredBytes, contentType, fileName, idleTimeoutMs, totalTimeoutMs)

    internal fun listManagedFiles(context: Context, path: String, limit: Int,) = com.obot.app.device.DeviceCapabilityService.listManagedFiles(context, path, limit)

    internal fun readManagedFile(context: Context, path: String,) = com.obot.app.device.DeviceCapabilityService.readManagedFile(context, path)

    internal fun deleteManagedFile(context: Context, path: String) = com.obot.app.device.DeviceCapabilityService.deleteManagedFile(context, path)

    internal fun writeAppFile(context: Context, input: java.io.InputStream, declaredBytes: Long, contentType: String?, fileName: String?,) = com.obot.app.device.DeviceCapabilityService.writeAppFile(context, input, declaredBytes, contentType, fileName)

    internal fun queryContacts(context: Context, query: String?, limit: Int, offset: Int,) = com.obot.app.device.DeviceCapabilityService.queryContacts(context, query, limit, offset)

    internal fun querySms(context: Context, limit: Int, offset: Int,) = com.obot.app.device.DeviceCapabilityService.querySms(context, limit, offset)

    internal fun capturePhoto(context: Context) = com.obot.app.device.DeviceCapabilityService.capturePhoto(context)

    internal fun currentLocation(context: Context) = com.obot.app.device.DeviceCapabilityService.currentLocation(context)

    internal fun dialPhone(context: Context, number: String,) = com.obot.app.device.DeviceCapabilityService.dialPhone(context, number)

    internal fun screenJson(context: Context, keepAwakeEnabled: Boolean) = com.obot.app.device.DeviceCapabilityService.screenJson(context, keepAwakeEnabled)

    internal fun setKeepAwake(context: Context, enabled: Boolean) = com.obot.app.device.DeviceCapabilityService.setKeepAwake(context, enabled)

    internal fun releaseKeepAwakeLock() = com.obot.app.device.DeviceCapabilityService.releaseKeepAwakeLock()

    internal fun applyKeepAwakeFromConfig(context: Context) = com.obot.app.device.DeviceCapabilityService.applyKeepAwakeFromConfig(context)

    internal fun wakeDecision(interactive: Boolean, locked: Boolean, secure: Boolean, dismissSwipe: Boolean,) = com.obot.app.device.DeviceCapabilityService.wakeDecision(interactive, locked, secure, dismissSwipe)

    internal fun wakeScreen(
        context: Context,
        dismissSwipe: Boolean,
    ): com.obot.app.api.ApiScreenWakeResult {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return com.obot.app.api.ApiScreenWakeResult("WAKE_FAILED", false, false, false)
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        @Suppress("DEPRECATION")
        val tempLock = power.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "obot:wake_once",
        ).apply { setReferenceCounted(false) }
        var acquired = false
        try {
            if (!power.isInteractive) {
                tempLock.acquire(15_000L)
                acquired = true
            }
            // 已成功持 ACQUIRE_CAUSES_WAKEUP 临时锁时按已点亮计算，避免系统状态异步刷新窗口误报失败。
            val woke = acquired
            val locked = keyguard?.isKeyguardLocked ?: false
            val secure = keyguard?.isKeyguardSecure ?: false
            val interactiveNow = power.isInteractive || woke
            if (wakeDecision(interactiveNow, locked, secure, dismissSwipe) == "LOCKED_SECURITY_REQUIRED") {
                return com.obot.app.api.ApiScreenWakeResult(
                    "LOCKED_SECURITY_REQUIRED", interactiveNow, locked, secure,
                )
            }
            if (locked && dismissSwipe) {
                val pointer = activePointer() ?: return com.obot.app.api.ApiScreenWakeResult(
                    "WAKE_FAILED", interactiveNow, locked, secure,
                )
                // 上滑解锁与原子动作共用执行槽与急停态，杜绝并发交错/急停后仍下发（t0151 f0003）；
                // 领取槽同时挂本地停态，急停触发后旧解锁不会与新动作并行。
                val lease = synchronized(executionLock) {
                    if (otaRunning.get() || taskRunning.get() || atomicRunning.get() ||
                        AgentStopHub.controller().isStopped()
                    ) {
                        null
                    } else {
                        acquireAtomicExecutionLocked(resetStop = false, interruptible = true)
                    }
                }
                if (lease == null) {
                    return com.obot.app.api.ApiScreenWakeResult(
                        "WAKE_FAILED", interactiveNow, keyguard?.isKeyguardLocked ?: locked, secure,
                    )
                }
                try {
                    if (!lease.stop.isStopped()) pointer.swipe(500, 950, 500, 150, 300)
                } catch (_: Exception) {
                    return com.obot.app.api.ApiScreenWakeResult(
                        "WAKE_FAILED", interactiveNow, keyguard?.isKeyguardLocked ?: locked, secure,
                    )
                } finally {
                    releaseAtomicExecutionLease(lease)
                }
                if (lease.stop.isStopped()) {
                    return com.obot.app.api.ApiScreenWakeResult(
                        "WAKE_FAILED", interactiveNow, keyguard?.isKeyguardLocked ?: locked, secure,
                    )
                }
                val stillLocked = keyguard?.isKeyguardLocked ?: false
                return com.obot.app.api.ApiScreenWakeResult(
                    if (stillLocked) "WOKE_LOCKED" else "UNLOCKED",
                    interactiveNow, stillLocked, secure,
                )
            }
            val nowLocked = keyguard?.isKeyguardLocked ?: locked
            return com.obot.app.api.ApiScreenWakeResult(
                if (!interactiveNow) "WAKE_FAILED" else if (nowLocked) "WOKE_LOCKED" else "AWAKE",
                interactiveNow, nowLocked, secure,
            )
        } catch (_: Exception) {
            val interactiveNow = runCatching { power.isInteractive }.getOrDefault(false) || acquired
            return com.obot.app.api.ApiScreenWakeResult(
                "WAKE_FAILED", interactiveNow,
                keyguard?.isKeyguardLocked ?: false, keyguard?.isKeyguardSecure ?: false,
            )
        } finally {
            if (acquired) runCatching { if (tempLock.isHeld) tempLock.release() }
        }
    }


    private fun fetchCurrentLocationOnce(context: Context, fine: Boolean): com.obot.app.api.ApiLocationResult =
        com.obot.app.device.DeviceCapabilityService.fetchCurrentLocationOnce(context, fine)

    internal fun activeTransport(): BleGattTransport? = transport
    internal fun activeClient(): BleHidClient? = clientOverride ?: wiredSession?.client ?: session?.client
    internal fun activeControlTransport(): ControlTransport =
        clientOverride?.let { ControlTransport.NONE }
            ?: wiredSession?.let { if (it.client.connected) ControlTransport.USB_CDC else ControlTransport.NONE }
            ?: session?.let { ControlTransport.BLE_GATT } ?: ControlTransport.NONE
    internal fun activePointer(): PointerExecutor? = pointerExecutor
    internal fun activeTextRouter(): TextInputRouter? = textRouter

    internal fun installTestPeripheral(
        client: BleHidClient,
        pointer: PointerExecutor? = null,
        router: TextInputRouter? = null,
        snapshot: PeripheralStatusSnapshot? = null,
    ) {
        synchronized(lock) {
            cancelBackgroundReconnectLocked()
            closeWiredLocked()
            closeSessionLocked()
            clientOverride = client
            pointerExecutor = pointer
            textRouter = router
            if (snapshot != null) {
                lastFirmwareHidReady = snapshot.hidReady
                lastFirmwareBleHidReady = snapshot.bleHidReady
                peripheralFlow.value = snapshot
            }
        }
    }

    /** 首屏 UI 单测只需发布外设快照，无需伪造控制客户端。 */
    internal fun installTestPeripheralSnapshot(snapshot: PeripheralStatusSnapshot) {
        synchronized(lock) { peripheralFlow.value = snapshot }
    }

    internal fun installTestVoiceRuntime(runtime: StandaloneVoiceRuntime) {
        synchronized(lock) {
            voiceRuntime?.speech?.hostSpeakingObserver = null
            voiceRuntime?.shutdown()
            runtime.speech.hostSpeakingObserver = ::onVoiceSpeakingChanged
            voiceRuntime = runtime
        }
    }

    internal fun resetForTest() {
        disconnectEpoch.incrementAndGet()
        synchronized(lock) {
            cancelBackgroundReconnectLocked()
            autoReconnectInFlight.set(false)
            lastAppContext?.let { AutoRecoveryPreferences.clearForTest(it) }
            lastAppContext = null
            autoReconnectConnector = null
            autoReconnectScheduler = null
            peripheralGattConnectOverride = null
            connectFailureTracker.reset()
            bondedPeripheralChecker = null
            hogpPolicy = BleHogpPolicy.DEFAULT
            hidInputMountedChecker = null
            lastFirmwareHidReady = false
            lastFirmwareBleHidReady = false
            voiceRuntime?.speech?.hostSpeakingObserver = null
            voiceRuntime?.shutdown()
            voiceRuntime = null
            uiVoiceStatusObserver = null
            runtimeLogs = null
            closeWiredLocked()
            usbWatcher?.stop()
            usbWatcher = null
            bluetoothWatcher?.stop()
            bluetoothWatcher = null
            wiredEndpointSource = null
            bleRestoreOverride = null
            closeSessionLocked()
            taskRunning.set(false)
            otaRunning.set(false)
            synchronized(executionLock) {
                activeAtomicClaim = 0L
                activeAtomicClaimInterruptible = false
                atomicRunning.set(false)
            }
            atomicAcquireHookForTest = null
            otaCancelled.set(false)
            otaTransportFactory = null
            testBundledFirmwareSource = null
            sessionCoordinator.usbManuallyDisconnected = false
            PeripheralUnpairCoordinator.resetForTest()
            phoneMicCaptureProvider = { defaultPhoneMicCapture() }
            peripheralEventStoreFactory = { ctx -> LocalAgentStore(ctx, AndroidKeystoreSecretStore(ctx)) }
            voiceSourceModeResolver = null
            scopeModeProvider = null
            recordPermissionChecker = { ctx ->
                ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            }
            recordPermissionRequester = defaultRecordPermissionRequester()
            externalStorageManagerChecker = { Environment.isExternalStorageManager() }
            cameraPhotoCapture = { context -> com.obot.app.device.DeviceCapabilityService.capturePhotoBytes(context) }
            currentLocationFetcher = { context, fine -> fetchCurrentLocationOnce(context, fine) }
            otaFlow.value = OtaUiState()
            sessionFlow.value = LiveSessionState()
            peripheralFlow.value = PeripheralStatusSnapshot()
            recordVersionFlow.value = 0L
            AgentStopHub.installStopListener(null)
            AgentStopHub.installHid(NoOpHidControl)
            AgentStopHub.controller().reset()
            testVlmHttpClient = null
        }
    }

    internal fun ensureVoiceRuntime(
        appContext: Context,
        store: LocalAgentStore,
        uiObserver: ((String) -> Unit)? = null,
    ): StandaloneVoiceRuntime = synchronized(lock) {        if (uiObserver != null) uiVoiceStatusObserver = uiObserver
        voiceRuntime ?: StandaloneVoiceRuntime(
            context = appContext,
            transportProvider = { transport },
            runGoal = { spokenGoal -> runSpokenGoal(appContext, spokenGoal, store) },
            onHardStop = { hardStop() },
            onStatus = { msg ->
                if (msg.startsWith("请直接回答：")) {
                    sessionFlow.update { cur ->
                        if (cur.phase == CapsulePhase.ASKING) cur.copy(voiceListening = true) else cur
                    }
                }
                val observer = uiVoiceStatusObserver
                if (observer != null) observer.invoke(msg) else VoiceNotice.showStatus(appContext, msg)
            },
            onFollowUpListeningChanged = { listening ->
                sessionFlow.update { cur ->
                    when {
                        // 追问窗口关闭且不可逆确认已过期：置过期墓碑，不让迟到回答续跑（t0112 f0011）。
                        !listening && irreversibleConfirmationExpired(cur) -> LiveSessionState(
                            phase = CapsulePhase.HANDOFF,
                            stepText = "不可逆操作确认已过期，任务已终止",
                            irreversibleExpired = true,
                        )
                        cur.phase == CapsulePhase.ASKING -> cur.copy(voiceListening = listening)
                        else -> cur
                    }
                }
            },
            onSpeakingChanged = ::onVoiceSpeakingChanged,
            phoneMic = phoneMicCaptureProvider(appContext),
            phoneMicPermission = object : PhoneMicPermission {
                override fun isGranted(): Boolean = recordPermissionChecker(appContext)
                override fun request(): Boolean = recordPermissionRequester()
            },
            sourceMode = { store.loadConfig().voiceSourceMode },
            peripheralMicState = { peripheralFlow.value.micState },
            peripheralConnected = { peripheralFlow.value.connected },
            onTranscript = voiceTranscriptTracker::record,
            minimalModeProvider = {
                runCatching { store.loadConfig().minimalMode }.getOrDefault(false)
            },
        ).also { voiceRuntime = it }
    }

    /** 最近一次语音识别终态（standalone 语音回读）。 */
    internal fun latestVoiceTranscript(): VoiceTranscriptRecord? = voiceTranscriptTracker.latest()

    /** 等待下一次语音识别终态；捕获/超时/并发占用/启动失败显式区分。 */
    internal fun captureVoiceTranscript(
        context: Context,
        store: LocalAgentStore,
        timeoutMs: Long,
    ): VoiceTranscriptOutcome =
        voiceTranscriptTracker.awaitNext(timeoutMs) { onCaptureStarted ->
            triggerManualVoiceListen(context, store, onCaptureStarted = onCaptureStarted)
        }

    internal fun runSpokenGoal(appContext: Context, spokenGoal: String, store: LocalAgentStore): RunResult {
        val observerSnapshot = uiVoiceStatusObserver
        val statusCb: (String) -> Unit = { msg -> observerSnapshot?.invoke(msg) }
        val activeWake = peripheralFlow.value.activeWakeWord
        val cleanDisplay = extractLatestSpokenDisplay(spokenGoal)
        return runManagedGoal(
            appContext = appContext,
            goal = spokenGoal,
            store = store,
            onStatus = statusCb,
            notifyVoiceFollowUp = false,
            source = TaskRecord.SOURCE_VOICE,
            wakeWord = activeWake,
            displayGoal = cleanDisplay,
        )
    }

    private fun extractLatestSpokenDisplay(rawGoal: String): String {
        val marker = "用户补充回答："
        val idx = rawGoal.lastIndexOf(marker)
        if (idx < 0) return rawGoal
        return rawGoal.substring(idx + marker.length).trim().removeSuffix("）").ifBlank { rawGoal }
    }

    internal fun runManagedGoal(
        appContext: Context,
        goal: String,
        store: LocalAgentStore,
        onStatus: (String) -> Unit,
        notifyVoiceFollowUp: Boolean,
        reportTerminalOnStatus: Boolean = false,
        source: String = TaskRecord.SOURCE_TYPED,
        wakeWord: String = "",
        displayGoal: String = goal,
        connectIfNeeded: (Context) -> PeripheralStatusSnapshot = { ctx -> connectPeripheral(ctx) },
        runner: ((Context, String, LocalAgentStore, AgentConfig, HardStopController, (String) -> Unit, Boolean) -> RunResult)? = null,
        presetExecutionClaim: Boolean = false,
    ): RunResult {
        ensureInitialized()
        val config = store.loadConfig()
        config.validationError()?.let { err ->
            if (presetExecutionClaim) releaseExecutionClaim(task = true)
            onStatus(err)
            return RunResult(LocalAgentRuntime.STATUS_BLOCKED_EXECUTION, 0, blockedReason = err)
        }
        val blockedReason = if (presetExecutionClaim) {
            null
        } else {
            synchronized(executionLock) {
                when {
                    otaRunning.get() -> "外设正在无线升级固件，请等待完成或中止后再启动任务"
                    taskRunning.get() -> "已有本地任务在执行，请先停止或等待结束"
                    atomicRunning.get() -> "已有原子操作在执行，请先停止或等待结束"
                    else -> {
                        taskRunning.set(true)
                        null
                    }
                }
            }
        }
        if (blockedReason != null) {
            onStatus(blockedReason)
            return RunResult(LocalAgentRuntime.STATUS_BLOCKED_EXECUTION, 0, blockedReason = blockedReason)
        }
        voiceRuntime?.speech?.cancel()
        voiceRuntime?.notifyTaskRunning(true)
        val stop = AgentStopHub.controller().apply { reset() }
        val shownGoal = displayGoal.ifBlank { goal }
        sessionFlow.value = LiveSessionState(
            activeGoal = goal,
            displayGoal = shownGoal,
            source = source,
            wakeWord = wakeWord,
            phase = CapsulePhase.RUNNING,
            stepText = "正在执行：$shownGoal",
        )
        val terminalPublished = AtomicBoolean(false)
        return try {
            if (activeClient()?.connected != true) {
                connectIfNeeded(appContext)
            }
            if (stop.isStopped()) {
                sessionFlow.update {
                    it.copy(phase = CapsulePhase.STOPPED, stepText = "已停止", voiceListening = false)
                }
                if (reportTerminalOnStatus) onStatus("任务已停止中止")
                return RunResult(LocalAgentRuntime.STATUS_STOPPED, 0)
            }
            val liveSnap = peripheralFlow.value
            if (liveSnap.connected && !liveSnap.hidReady) {
                val reason = "外设控制通道已连接，但系统蓝牙输入通道未就绪；请恢复输入或在系统蓝牙中开启「输入设备」"
                sessionFlow.value = LiveSessionState()
                onStatus(reason)
                return RunResult(LocalAgentRuntime.STATUS_BLOCKED_EXECUTION, 0, blockedReason = reason)
            }
            val result = if (runner != null) {
                runner(appContext, goal, store, config, stop, onStatus, notifyVoiceFollowUp)
            } else {
                executeConfiguredGoal(
                    appContext = appContext,
                    goal = goal,
                    displayGoal = shownGoal,
                    source = source,
                    wakeWord = wakeWord,
                    store = store,
                    config = config,
                    stop = stop,
                    onStatus = onStatus,
                    notifyVoiceFollowUp = notifyVoiceFollowUp,
                    onRecordPersistedBeforeSpeech = { persistedResult, upcomingSpeech ->
                        if (terminalPublished.compareAndSet(false, true)) {
                            applyTerminalSessionState(
                                fullGoal = goal,
                                shownGoal = shownGoal,
                                source = source,
                                wakeWord = wakeWord,
                                result = persistedResult,
                                notifyVoiceFollowUp = notifyVoiceFollowUp,
                                upcomingSpeech = upcomingSpeech,
                            )
                            recordVersionFlow.value = recordVersionFlow.value + 1
                        }
                    },
                )
            }
            if (terminalPublished.compareAndSet(false, true)) {
                applyTerminalSessionState(
                    fullGoal = goal,
                    shownGoal = shownGoal,
                    source = source,
                    wakeWord = wakeWord,
                    result = result,
                    notifyVoiceFollowUp = notifyVoiceFollowUp,
                )
                recordVersionFlow.value = recordVersionFlow.value + 1
            }
            if (reportTerminalOnStatus) {
                when {
                    result.status == LocalAgentRuntime.STATUS_FINISHED || result.status == LocalAgentRuntime.STATUS_FINISHED_PARTIAL || result.status == LocalAgentRuntime.STATUS_ASK_USER -> Unit
                    result.status == LocalAgentRuntime.STATUS_STOPPED -> onStatus("任务已停止中止")
                    result.blockedReason.isNotBlank() -> onStatus("任务中止（${result.status}）：${result.blockedReason}")
                    else -> onStatus("任务中止（${result.status}）")
                }
            }
            result
        } catch (e: Exception) {
            Log.w(TAG, "runManagedGoal failed: ${e.message}")
            val reason = e.message ?: e.javaClass.simpleName
            sessionFlow.value = LiveSessionState()
            onStatus("任务异常：$reason")
            RunResult(LocalAgentRuntime.STATUS_BLOCKED_EXECUTION, 0, blockedReason = reason)
        } finally {
            voiceRuntime?.notifyTaskRunning(false)
            releaseExecutionClaim(task = true)
        }
    }

    private class AtomicExecutionLease(
        val token: Long,
        val stop: HardStopController,
        val cancelForGlobalStop: () -> Unit,
    )

    /** 调用方必须持有 [executionLock]：槽领取、reset 与急停回调注册保持原子。 */
    private fun acquireAtomicExecutionLocked(
        resetStop: Boolean,
        interruptible: Boolean,
    ): AtomicExecutionLease {
        val token = atomicClaimSeq.incrementAndGet()
        activeAtomicClaim = token
        activeAtomicClaimInterruptible = interruptible
        atomicRunning.set(true)
        val globalStop = AgentStopHub.controller()
        if (resetStop) globalStop.reset()
        val stop = HardStopController()
        val cancelForGlobalStop: () -> Unit = { stop.trigger() }
        // 测试接缝：验证领取后注册前窗口内急停不会插入清槽。
        atomicAcquireHookForTest?.invoke()
        globalStop.register(cancelForGlobalStop)
        return AtomicExecutionLease(token, stop, cancelForGlobalStop)
    }

    private fun releaseAtomicExecutionLease(lease: AtomicExecutionLease) {
        synchronized(executionLock) {
            AgentStopHub.controller().unregister(lease.cancelForGlobalStop)
            if (activeAtomicClaim == lease.token) {
                activeAtomicClaim = 0L
                activeAtomicClaimInterruptible = false
                atomicRunning.set(false)
            }
        }
    }

    private fun releaseExecutionClaim(task: Boolean) {
        synchronized(executionLock) {
            if (task) taskRunning.set(false)
        }
    }

    internal fun applyTerminalSessionState(
        fullGoal: String,
        shownGoal: String,
        source: String,
        wakeWord: String,
        result: RunResult,
        notifyVoiceFollowUp: Boolean,
        upcomingSpeech: String? = null,
    ) {
        val cleanSpeech = upcomingSpeech?.trim().orEmpty()
        val willSpeak = cleanSpeech.isNotEmpty()
        when (result.status) {
            LocalAgentRuntime.STATUS_ASK_USER -> {
                val question = result.reply.ifBlank { "请确认下一步操作" }
                val activeVoice = voiceRuntime?.coordinator?.state.let {
                    it == VoiceDialogState.SPEAKING_QUESTION || it == VoiceDialogState.AWAITING_FOLLOW_UP
                }
                val listening = peripheralFlow.value.connected && !willSpeak && (!notifyVoiceFollowUp || activeVoice)
                sessionFlow.value = LiveSessionState(
                    activeGoal = fullGoal,
                    displayGoal = shownGoal,
                    source = source,
                    wakeWord = wakeWord,
                    phase = CapsulePhase.ASKING,
                    stepText = question,
                    stepsCompleted = result.stepsExecuted,
                    liveNotes = result.notes,
                    liveProgress = result.noteProgress,
                    pendingQuestion = question,
                    pendingQuestionAtMs = System.currentTimeMillis(),
                    voiceListening = listening,
                    speaking = willSpeak,
                    speakingText = if (willSpeak) cleanSpeech else "",
                )
            }
            LocalAgentRuntime.STATUS_STOPPED -> {
                sessionFlow.value = LiveSessionState(
                    activeGoal = fullGoal,
                    displayGoal = shownGoal,
                    source = source,
                    wakeWord = wakeWord,
                    phase = CapsulePhase.STOPPED,
                    stepText = "已停止",
                    stepsCompleted = result.stepsExecuted,
                    liveNotes = result.notes,
                    liveProgress = result.noteProgress,
                )
            }
            LocalAgentRuntime.STATUS_BLOCKED_RISK -> {
                val kind = result.handoffKind
                    ?: RiskHandoffKind.inferFromText(result.reply.ifBlank { result.blockedReason })
                val reason = result.reply.ifBlank { result.blockedReason }
                    .ifBlank { "请本人核对当前页面后继续" }
                sessionFlow.value = LiveSessionState(
                    activeGoal = fullGoal,
                    displayGoal = shownGoal,
                    source = source,
                    wakeWord = wakeWord,
                    phase = CapsulePhase.HANDOFF,
                    stepText = when (kind) {
                        RiskHandoffKind.SAFETY -> "安全风险已停手"
                        RiskHandoffKind.SELF_APP -> "自身界面已停手"
                        RiskHandoffKind.CONFIRM -> "待本人确认"
                    },
                    stepsCompleted = result.stepsExecuted,
                    liveNotes = result.notes,
                    liveProgress = result.noteProgress,
                    handoffReason = reason,
                    handoffKind = kind,
                    speaking = willSpeak,
                    speakingText = if (willSpeak) cleanSpeech else "",
                )
            }
            else -> {
                sessionFlow.value = if (willSpeak) {
                    LiveSessionState(
                        activeGoal = fullGoal,
                        displayGoal = shownGoal,
                        source = source,
                        wakeWord = wakeWord,
                        phase = CapsulePhase.SPEAKING,
                        stepText = cleanSpeech,
                        stepsCompleted = result.stepsExecuted,
                        liveNotes = result.notes,
                        liveProgress = result.noteProgress,
                        speaking = true,
                        speakingText = cleanSpeech,
                    )
                } else {
                    LiveSessionState()
                }
            }
        }
    }

    internal fun buildExtraContext(
        store: LocalAgentStore,
        scopeMode: AgentScopeMode,
    ): List<String> {
        if (scopeMode != AgentScopeMode.DAILY) return emptyList()
        return buildList {
            store.loadRecords().take(5).asReversed().forEach { r ->
                add(
                    buildString {
                        append("近期对话：用户「").append(r.goal.take(40)).append("」→ 状态=").append(r.status)
                        if (r.reply.isNotBlank()) append("，回复=").append(r.reply.take(60))
                        if (r.blockedReason.isNotBlank()) append("，原因=").append(r.blockedReason.take(60))
                    }
                )
            }
        }
    }

    private fun executeConfiguredGoal(
        appContext: Context,
        goal: String,
        displayGoal: String,
        source: String,
        wakeWord: String,
        store: LocalAgentStore,
        config: AgentConfig,
        stop: HardStopController,
        onStatus: (String) -> Unit,
        notifyVoiceFollowUp: Boolean,
        onRecordPersistedBeforeSpeech: (RunResult, String?) -> Unit = { _, _ -> },
    ): RunResult {
        // 绝不把内部任务状态闭包覆写进全局 UI 语音观察者，杜绝 runSpokenGoal 状态回调自递归崩溃
        val voice = ensureVoiceRuntime(appContext, store)
        val frameSource = OnDemandFrameSource(
            captureOneShot = {
                ObotAccessibilityService.instance?.captureOnDemandShot(
                    maxShortSidePx = config.captureMaxShortSide,
                ) ?: CaptureShotResult.Failed("无障碍服务未就绪")
            },
            canCapture = { ObotAccessibilityService.instance?.canCaptureNow() == true },
            stop = stop,
            windowTokenProvider = { ObotAccessibilityService.instance?.currentSecureWindowToken() },
        )
        val observer = AccessibilityUiObserver(
            serviceProvider = { ObotAccessibilityService.instance },
            secureFrameProvider = {
                frameSource.lastFrameSecure || (ObotAccessibilityService.instance?.isLastCaptureSecure() == true)
            },
            packageAllowed = { pkg -> AgentPackages.isPackageAllowed(pkg, config.scopeMode) },
            protectedFieldsAllowed = { !config.riskGuardEnabled },
        )
        val actuator = PeripheralActuator(
            clientProvider = { activeClient() },
            pointerProvider = { pointerExecutor },
            textRouterProvider = { textRouter },
            launcher = { target ->
                launchTarget(
                    context = appContext,
                    target = target,
                    scopeMode = config.scopeMode,
                    foregroundProvider = { currentForegroundPackage() },
                    stop = stop,
                )
            },
            stop = stop,
            volumeStepper = { up -> stepMediaVolume(appContext, up) },
            uiSignatureProvider = { observer.contentSignature() },
        )
        val wrappedUiStatus: (String) -> Unit = { msg ->
            sessionFlow.update { cur ->
                if (cur.phase == CapsulePhase.RUNNING && msg.isNotBlank()) {
                    cur.copy(stepText = msg)
                } else {
                    cur
                }
            }
            onStatus(msg)
        }
        val feedback = FilteredVoiceFeedback(
            announceSteps = { store.loadConfig().announceSteps },
            speech = voice.speech,
            onUiMessage = wrappedUiStatus,
            speakAskUser = false,
            deferTerminalSpeech = true,
        )
        wrappedUiStatus("执行中：$displayGoal")
        val controller = LocalAgentController(
            store = store,
            config = config,
            frames = frameSource,
            observer = observer,
            actuator = actuator,
            feedback = feedback,
            httpClient = testVlmHttpClient ?: vlmHttpClient,
            stop = stop,
            onStepSnapshot = { steps, notebook ->
                sessionFlow.update { cur ->
                    if (cur.phase == CapsulePhase.RUNNING) {
                        cur.copy(
                            stepsCompleted = steps,
                            liveNotes = notebook.notes,
                            liveProgress = notebook.progress,
                        )
                    } else {
                        cur
                    }
                }
            },
            extraContext = { buildExtraContext(store, config.scopeMode) },
            runtimeLog = RuntimeLogSinkAdapter(runtimeLogStore(appContext, store)) { store.loadConfig() },
            toolbox = object : HarnessToolbox {
                override fun listApps(query: String): String =
                    if (config.scopeMode == AgentScopeMode.DAILY) {
                        InstalledAppResolver.listInstalledAppsFormatted(appContext, query)
                    } else {
                        "- 欧宝测试：${AgentPackages.TEST_APP}\n- 设置：${AgentPackages.SETTINGS}"
                    }

                override fun readScreen(): String = observer.readFullScreenText()

                override fun resolveElementCenter(target: String): Pair<Int, Int>? =
                    observer.findElementNormalizedCenter(target)

                override fun resolveTarget(target: String): TargetResolution =
                    observer.resolveTarget(target)

                override fun resolveLaunchPackage(target: String): String? =
                    InstalledAppResolver.resolvePackage(appContext, target)

                override fun remember(key: String, value: String): String {
                    store.putMemory(key, value)
                    return "已记住用户偏好：$key=$value"
                }

                override fun resolveForegroundAppLabel(packageName: String): String =
                    InstalledAppResolver.resolveAppLabel(appContext, packageName)

                override fun currentTimeSummary(): String =
                    SimpleDateFormat("yyyy-MM-dd EEEE HH:mm", Locale.CHINA).format(Date())
            },
        )
        val result = controller.runGoalBlocking(
            goal = goal,
            displayGoal = displayGoal,
            source = source,
            wakeWord = wakeWord,
        )
        val deferredSpeech = feedback.takeDeferredTerminalSpeech()?.takeIf {
            it.isNotBlank() && !stop.isStopped()
        }
        val upcomingSpeech = when {
            result.status == LocalAgentRuntime.STATUS_ASK_USER && notifyVoiceFollowUp && !stop.isStopped() ->
                result.reply.ifBlank { "请确认下一步操作" }
            result.status != LocalAgentRuntime.STATUS_ASK_USER -> deferredSpeech
            else -> null
        }
        // 先完成聊天记录落盘通知与会话状态切换，再启动 TTS 语音播报
        onRecordPersistedBeforeSpeech(result, upcomingSpeech)
        if (deferredSpeech != null && !stop.isStopped()) {
            val spoken = voice.speech.speak(deferredSpeech)
            if (!spoken) {
                applySpeakingState(speaking = false, text = "")
            }
        }
        if (notifyVoiceFollowUp) {
            voice.onGoalFinished(goal, result)
            if (result.status == LocalAgentRuntime.STATUS_ASK_USER && !voice.speech.isSpeaking()) {
                applySpeakingState(speaking = false, text = "")
            }
        }
        return result
    }

    internal fun handleLinkTransition(origin: BleBridgeSession, state: String) {
        var shouldCancelVoice = false
        var scheduleFollowUpBackoff: Context? = null
        synchronized(lock) {
            if (session !== origin) return
            when (state) {
                "disconnected", "reconnect_failed" -> {
                    shouldCancelVoice = true
                    scheduleFollowUpBackoff = handleLinkLostLocked(state)
                }
                "reconnected" -> handleReconnectedLocked(origin)
                else -> Unit
            }
        }
        if (shouldCancelVoice) voiceRuntime?.cancelAll()
        scheduleFollowUpBackoff?.let { ctx ->
            scheduleBackgroundReconnect(
                appContext = ctx,
                attempt = 0,
                delayMs = backgroundReconnectDelayMs(0),
            )
        }
    }

    private fun handleLinkLostLocked(state: String): Context? {
        lastFirmwareHidReady = false
        lastFirmwareBleHidReady = false
        updatePeripheral { disconnectedPeripheralSnapshot(it, state) }
        if (state != "reconnect_failed" || otaRunning.get() || wiredSession != null) return null
        val ctx = lastAppContext ?: return null
        if (AutoRecoveryPreferences.isPeripheralManuallyDisconnected(ctx)) return null
        return ctx
    }

    private fun handleReconnectedLocked(origin: BleBridgeSession) {
        cancelBackgroundReconnectLocked()
        // 鉴权成功不等于 HID 报告面恢复：先发布显式“校验中”态，待 status/wake_list/ota_info
        // 串行刷新落盘后再发布真实就绪位与清除告警，避免形成绿色假就绪窗口。
        lastFirmwareHidReady = false
        lastFirmwareBleHidReady = false
        updatePeripheral { reconnectedPendingSnapshot(it) }
        transport?.readRemoteRssi()
        lastAppContext?.let { ctx ->
            runCatching {
                voiceRuntime?.syncVoiceSourceMode(
                    resolveVoiceSourceMode(LocalAgentStore(ctx, AndroidKeystoreSecretStore(ctx))),
                )
            }.onFailure { Log.w(TAG, "resync voice source mode failed: ${it.message}") }
        }
        scope.launch { refreshAfterReconnect(origin) }
    }

    private fun refreshAfterReconnect(origin: BleBridgeSession) {
        val refreshed = runCatching { buildConnectedPeripheralSnapshot(origin.client) }.getOrNull() ?: return
        val applied = synchronized(lock) {
            // 复核窗口内可能再次断链；只有会话仍是当前会话且链路仍在线时才允许回写，
            // 否则旧连接的 status 会把 pending 态覆盖成 connected=true 的假绿。
            if (!canApplyReconnectedRefresh(session === origin, origin.client.connected)) {
                false
            } else {
                updatePeripheral { cur -> mergeRefreshedSnapshot(cur, refreshed) }
                true
            }
        }
        if (applied) transport?.readRemoteRssi()
        if (!applied || !shouldRetryConnectAfterRefresh(refreshed, otaRunning.get())) return
        val appContext = synchronized(lock) {
            if (wiredSession != null) null else lastAppContext
        } ?: return
        if (AutoRecoveryPreferences.isPeripheralManuallyDisconnected(appContext)) return
        connectPeripheral(appContext)
    }

    private fun bindConnectedSessionLocked(
        appContext: Context,
        newSession: BleBridgeSession,
        newTransport: BleGattTransport,
    ): PeripheralStatusSnapshot {
        session = newSession
        transport = newTransport
        AutoRecoveryPreferences.markPeripheralConnected(appContext)
        newTransport.onRssiRead = { rssi ->
            updatePeripheral { cur -> if (cur.connected && transport === newTransport) cur.copy(rssiDbm = rssi) else cur }
        }
        val snapshot = installControlStackLocked(
            appContext = appContext,
            client = newSession.client,
            identity = newTransport.peripheralIdentity(),
            kind = ControlTransport.BLE_GATT,
        )
        newTransport.readRemoteRssi()
        return snapshot
    }

    /** 指针执行器、文字路由与状态快照共用一套装配，BLE 与有线仅传输不同。 */
    private fun installControlStackLocked(
        appContext: Context,
        client: BleHidClient,
        identity: com.obot.app.bridge.PeripheralIdentity?,
        kind: ControlTransport,
    ): PeripheralStatusSnapshot {
        // A real link replaces any test-injected client so `activeClient()` and
        // pointer traffic can never diverge from the installed transport.
        clientOverride = null
        registerInputDeviceMonitorLocked(appContext)
        val agentStore = LocalAgentStore(appContext, AndroidKeystoreSecretStore(appContext))
        ensureVoiceRuntime(appContext, agentStore)
        voiceRuntime?.syncVoiceSourceMode(resolveVoiceSourceMode(agentStore))
        val prefs = SharedPrefsBlePointerPreferenceStore(appContext)
        val deviceKey = SharedPrefsBlePointerPreferenceStore.currentDeviceKey(identity?.address)
        val executor = PointerExecutor(
            client = client,
            preferenceStore = prefs,
            deviceKey = deviceKey,
            bleAbsProbe = AndroidBleAbsProbe(),
            systemBleHidReadyProvider = ::isSystemBleHidMounted,
            screenSizeProvider = {
                val metrics = appContext.resources.displayMetrics
                metrics.widthPixels to metrics.heightPixels
            },
        )
        pointerExecutor = executor
        textRouter = buildStandaloneTextRouter(appContext, executor) {
            agentStore.loadConfig().riskGuardEnabled
        }

        val snapshot = buildConnectedPeripheralSnapshot(client, kind)
        return updatePeripheral {
            snapshot.copy(
                deviceAddress = identity?.address.orEmpty(),
                deviceName = identity?.name.orEmpty(),
                boardId = snapshot.boardId.ifBlank {
                    identity?.name?.takeIf { it.startsWith("obot-") }.orEmpty()
                },
            )
        }
    }

    /** 刷新快照合并：新快照缺失的板号/设备名/地址保留当前会话已知值（同会话不倒退）。 */
    private fun mergeRefreshedSnapshot(
        cur: PeripheralStatusSnapshot,
        refreshed: PeripheralStatusSnapshot,
    ): PeripheralStatusSnapshot = refreshed.copy(
        boardId = refreshed.boardId.ifBlank {
            cur.boardId.ifBlank { cur.deviceName.takeIf { it.startsWith("obot-") }.orEmpty() }
        },
        deviceName = refreshed.deviceName.ifBlank { cur.deviceName },
        deviceAddress = refreshed.deviceAddress.ifBlank { cur.deviceAddress },
        rssiDbm = refreshed.rssiDbm ?: cur.rssiDbm,
        transport = keepPhysicalTransport(refreshed.transport, cur.transport),
    )

    internal fun buildConnectedPeripheralSnapshot(
        client: BleHidClient,
        kind: ControlTransport = ControlTransport.BLE_GATT,
    ): PeripheralStatusSnapshot {
        val statusResult = runCatching { client.statusInfo() }
        val status = statusResult.getOrNull()
        val otaInfo = runCatching { OtaProtocolParser.parseInfo(client.send("ota_info")) }.getOrNull()
        val boardProfile = otaInfo?.boardProfile?.takeIf { it.isNotBlank() }
            ?: status?.boardProfile.orEmpty()
        val supportsWakeCatalog = boardProfile != BoardProfiles.GENERIC_4M
        val catalogResult = if (supportsWakeCatalog) runCatching { client.wakeList() } else null
        val (words, active, wakeError) = if (catalogResult == null) {
            Triple(emptyList<String>(), "", null)
        } else {
            catalogResult.fold(
                onSuccess = { catalog ->
                    if (catalog.words.isEmpty()) {
                        Triple(emptyList<String>(), "", "外设未烧录唤醒词模型（空词表）")
                    } else {
                        val activeWord = catalog.active?.takeIf { it in catalog.words }.orEmpty()
                        Triple(catalog.words, activeWord, null)
                    }
                },
                onFailure = { err ->
                    Triple(emptyList(), "", "读取板载唤醒词失败：${err.message ?: err.javaClass.simpleName}")
                },
            )
        }
        val statusError = statusResult.exceptionOrNull()?.let {
            "读取外设状态失败：${it.message ?: it.javaClass.simpleName}"
        }
        val rollbackWarning = if (otaInfo?.rollbackDetected == true) {
            "检测到最近一次升级已回滚（无效槽位：${otaInfo.lastInvalidSlot ?: "未知"}）"
        } else null
        lastFirmwareHidReady = status?.hidReady == true
        lastFirmwareBleHidReady = status?.bleHidReady == true
        val sysOk = status?.mode == HidMode.USB_ABS || isSystemBleHidMounted()
        val hidOk = lastFirmwareHidReady && sysOk
        val bleHidOk = lastFirmwareBleHidReady && sysOk
        val hidWarning = if (status != null && !hidOk) {
            "系统蓝牙输入通道未就绪，请在蓝牙设置中确认已开启「输入设备」"
        } else null
        return PeripheralStatusSnapshot(
            connected = true,
            hidReady = hidOk,
            bleHidReady = bleHidOk,
            linkSummary = if (hidOk) {
                "外设已连接（模式：${status?.mode?.name?.lowercase() ?: "unknown"}）"
            } else {
                "控制已连接 · 蓝牙输入未就绪"
            },
            mode = status?.mode ?: HidMode.UNKNOWN,
            wakeWords = words,
            activeWakeWord = active,
            wakeCatalogError = wakeError,
            micState = status?.micState ?: com.obot.app.bridge.HidMicState.UNKNOWN,
            lastError = statusError ?: hidWarning ?: rollbackWarning ?: wakeError,
            blePaired = status?.blePaired,
            pairingWindowOpen = status?.pairingWindowOpen,
            pairingWindowRemainingSec = status?.pairingWindowRemainingSec,
            fwVersion = otaInfo?.version.orEmpty(),
            boardProfile = boardProfile,
            otaSlot = otaInfo?.slot.orEmpty(),
            otaState = otaInfo?.state.orEmpty(),
            otaRollbackDetected = otaInfo?.rollbackDetected ?: false,
            otaLastInvalidSlot = otaInfo?.lastInvalidSlot,
            transport = resolvedConnectedTransport(status?.transport, kind),
            boardId = status?.boardId.orEmpty(),
        )
    }

    private fun releasePeripheral() {
        val activeClient = activeClient() ?: return
        val onMain = runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)
        val releaseAction = {
            runCatching { activeClient.emergencyStop() }
                .onFailure { Log.w(TAG, "emergencyStop failed: ${it.message}") }
        }
        if (onMain) {
            emergencyExecutor.execute { releaseAction() }
        } else {
            releaseAction()
        }
    }

    internal fun applyLiveStatusJson(rawJson: String) {
        val parsed = runCatching { HidProtocol.parseStatus(rawJson) }
            .onFailure { Log.w(TAG, "applyLiveStatusJson parse failed: ${it.message}; raw=${rawJson.take(160)}") }
            .getOrNull() ?: return
        updatePeripheral { cur ->
            if (!cur.connected) cur else {
                lastFirmwareHidReady = parsed.hidReady
                lastFirmwareBleHidReady = parsed.bleHidReady
                val sysOk = parsed.mode == HidMode.USB_ABS || isSystemBleHidMounted()
                val hidOk = parsed.hidReady && sysOk
                val bleHidOk = parsed.bleHidReady && sysOk
                val clearedErr = if (hidOk && cur.lastError?.contains("输入通道未就绪") == true) {
                    null
                } else if (!hidOk && cur.lastError == null) {
                    "系统蓝牙输入通道未就绪，请在蓝牙设置中确认已开启「输入设备」"
                } else {
                    cur.lastError
                }
                val wakeState = resolveLiveWakeState(parsed.boardProfile, cur)
                val nextLastError = if (
                    cur.lastError != null && cur.lastError == cur.wakeCatalogError &&
                    cur.wakeCatalogError != null && wakeState.wakeCatalogError == null
                ) {
                    null
                } else {
                    clearedErr
                }
                cur.copy(
                    hidReady = hidOk,
                    bleHidReady = bleHidOk,
                    mode = parsed.mode,
                    micState = parsed.micState,
                    linkSummary = if (hidOk) {
                        "外设已连接（模式：${parsed.mode.name.lowercase()}）"
                    } else {
                        "控制已连接 · 蓝牙输入未就绪"
                    },
                    blePaired = parsed.blePaired ?: cur.blePaired,
                    pairingWindowOpen = parsed.pairingWindowOpen ?: cur.pairingWindowOpen,
                    pairingWindowRemainingSec = parsed.pairingWindowRemainingSec ?: cur.pairingWindowRemainingSec,
                    transport = keepPhysicalTransport(parsed.transport, cur.transport),
                    boardId = parsed.boardId.ifBlank { cur.boardId },
                    boardProfile = wakeState.boardProfile,
                    wakeCatalogError = wakeState.wakeCatalogError,
                    wakeWords = wakeState.wakeWords,
                    activeWakeWord = wakeState.activeWakeWord,
                    lastError = nextLastError,
                )
            }
        }
    }

    private fun isSystemBleHidMounted(): Boolean {
        hidInputMountedChecker?.let { return it() }
        return if (transport != null) BleHogpCoordinator.isPeripheralInputDeviceMounted() else true
    }

    internal fun refreshSystemHidReadiness() {
        updatePeripheral { cur ->
            if (!cur.connected || cur.mode == HidMode.USB_ABS) cur else {
                val sysOk = isSystemBleHidMounted()
                val hidOk = lastFirmwareHidReady && sysOk
                val bleOk = lastFirmwareBleHidReady && sysOk
                val err = if (hidOk && cur.lastError?.contains("输入通道未就绪") == true) null
                else if (!hidOk && cur.lastError == null) "系统蓝牙输入通道未就绪，请在蓝牙设置中确认已开启「输入设备」"
                else cur.lastError
                cur.copy(
                    hidReady = hidOk,
                    bleHidReady = bleOk,
                    linkSummary = if (hidOk) "外设已连接（模式：${cur.mode.name.lowercase()}）" else "控制已连接 · 蓝牙输入未就绪",
                    lastError = err,
                )
            }
        }
    }

    internal fun registerInputDeviceMonitorLocked(appContext: Context) {
        unregisterInputDeviceMonitorLocked()
        val im = runCatching { appContext.getSystemService(Context.INPUT_SERVICE) as? InputManager }.getOrNull() ?: return
        val l = object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(id: Int) = refreshSystemHidReadiness()
            override fun onInputDeviceRemoved(id: Int) = refreshSystemHidReadiness()
            override fun onInputDeviceChanged(id: Int) = refreshSystemHidReadiness()
        }
        runCatching { im.registerInputDeviceListener(l, Handler(Looper.getMainLooper())); registeredInputManager = im; registeredInputListener = l }
    }

    private fun unregisterInputDeviceMonitorLocked() {
        val im = registeredInputManager; val l = registeredInputListener
        registeredInputManager = null; registeredInputListener = null
        if (im != null && l != null) runCatching { im.unregisterInputDeviceListener(l) }
    }

    private fun closeSessionLocked() {
        unregisterInputDeviceMonitorLocked()
        lastFirmwareHidReady = false
        lastFirmwareBleHidReady = false
        transport?.onAudioPacket = null
        transport?.onStatusJson = null
        transport?.onControlEvent = null
        transport?.onRssiRead = null
        session?.close()
        session = null
        transport = null
        clientOverride = null
        pointerExecutor = null
        textRouter = null
    }

    private fun updatePeripheral(
        transform: (PeripheralStatusSnapshot) -> PeripheralStatusSnapshot,
    ): PeripheralStatusSnapshot {
        peripheralFlow.update(transform)
        return peripheralFlow.value
    }
}

/** 断链/重连失败时立即撤销就绪位，避免旧 hidReady 在离线快照上继续生效。 */
internal fun disconnectedPeripheralSnapshot(
    current: PeripheralStatusSnapshot,
    state: String,
): PeripheralStatusSnapshot = current.copy(
    connected = false,
    hidReady = false,
    bleHidReady = false,
    // `transport` means "active control link": a dropped link must report none,
    // otherwise `/v1/peripheral` keeps advertising the stale wired/Bluetooth link.
    transport = ControlTransport.NONE,
    linkSummary = "外设已断开（$state）",
    rssiDbm = null,
)

/** GATT 连接失败同样必须撤销旧 `transport`，否则未连接时仍会报 `ble_gatt`。 */
internal fun connectFailedPeripheralSnapshot(
    current: PeripheralStatusSnapshot,
    error: String,
): PeripheralStatusSnapshot = disconnectedPeripheralSnapshot(current, "connect_failed").copy(
    linkSummary = "未连接到外设",
    lastError = error,
)

/** 重连鉴权成功但 HID 报告面尚未复核前发布显式校验中态，禁止沿用断链前的绿色就绪。 */
internal fun reconnectedPendingSnapshot(
    current: PeripheralStatusSnapshot,
): PeripheralStatusSnapshot = current.copy(
    connected = true,
    hidReady = false,
    bleHidReady = false,
    // 断链快照会把 transport 清为 none；重连恢复必须同步恢复真实链路，
    // 否则整个校验窗口内 /v1/health、/v1/device、mDNS TXT 都会错报无链路。
    transport = keepPhysicalTransport(reported = null, current = current.transport),
    linkSummary = "外设已自动重连，正在校验输入通道",
    lastError = "正在校验外设输入通道…",
)

internal data class LiveWakeState(
    val boardProfile: String,
    val wakeCatalogError: String?,
    val wakeWords: List<String>,
    val activeWakeWord: String,
)

/** 实时状态推送的板型/唤醒词状态：generic_4m 无麦板清空唤醒态，其余保留已有结果。 */
internal fun resolveLiveWakeState(
    reportedProfile: String,
    current: PeripheralStatusSnapshot,
): LiveWakeState {
    val boardProfile = reportedProfile.ifBlank { current.boardProfile }
    if (boardProfile == BoardProfiles.GENERIC_4M) {
        return LiveWakeState(boardProfile, null, emptyList(), "")
    }
    return LiveWakeState(boardProfile, current.wakeCatalogError, current.wakeWords, current.activeWakeWord)
}

/** 在连快照保留实际物理链路：新上报 `none` 或缺失时沿用当前链路，仍未知才回退 BLE_GATT。 */
internal fun keepPhysicalTransport(
    reported: ControlTransport?,
    current: ControlTransport,
): ControlTransport = reported?.takeIf { it != ControlTransport.NONE }
    ?: current.takeIf { it != ControlTransport.NONE }
    ?: ControlTransport.BLE_GATT

/** 已连接快照的链路以实际建立的控制通道为准，绝不采信固件空闲超时后的 `none`。 */
internal fun resolvedConnectedTransport(
    reported: ControlTransport?,
    expected: ControlTransport,
): ControlTransport = when {
    expected != ControlTransport.NONE -> expected
    reported != null && reported != ControlTransport.NONE -> reported
    else -> ControlTransport.NONE
}

/** 重连异步刷新只有在会话仍是当前会话且链路仍在线时才允许回写。 */
internal fun canApplyReconnectedRefresh(sessionMatches: Boolean, linkConnected: Boolean): Boolean =
    sessionMatches && linkConnected
