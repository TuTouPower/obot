package com.obot.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.input.safeRecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal enum class StandbyMode { NONE, STANDALONE }

internal data class SharingState(
    val connected: Boolean = false,
    val sharing: Boolean = false,
    val standbyMode: StandbyMode = StandbyMode.NONE,
    val message: String = "未待命",
    val onDemandCaptures: Long = 0L,
)

internal data class SecureCaptureState(
    val secure: Boolean = false,
    val window: ObotAccessibilityService.SecureWindowToken? = null,
    val transitionEpoch: Long = 0L,
)

internal sealed interface SecureCaptureTransition {
    data object None : SecureCaptureTransition
    data class BindActivityClass(val window: ObotAccessibilityService.SecureWindowToken) : SecureCaptureTransition
    data object Clear : SecureCaptureTransition
}

/** 纯函数：根据受保护捕获状态与窗口事件包名/类名判定补绑未知类名、切窗清态或无变化。 */
internal fun resolveSecureCaptureTransition(
    state: SecureCaptureState,
    pkg: String,
    cls: String?,
): SecureCaptureTransition {
    if (!state.secure) return SecureCaptureTransition.None
    val captured = state.window ?: return SecureCaptureTransition.None
    if (captured.packageName == pkg && captured.activityClassName == null && cls != null) {
        return SecureCaptureTransition.BindActivityClass(captured.copy(activityClassName = cls))
    }
    val winChanged = (captured.packageName != null && captured.packageName != pkg) ||
        (captured.activityClassName != null && cls != null && cls != captured.activityClassName)
    return if (winChanged) SecureCaptureTransition.Clear else SecureCaptureTransition.None
}

class ObotAccessibilityService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    private val controls by lazy { SharingNotification(this) }
    private val keyguard by lazy { getSystemService(KeyguardManager::class.java) }
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private val onDemandCaptureCounter = AtomicLong(0L)
    private var capsuleController: EdgeCapsuleOverlayController? = null
    private var screenWakeReceiverRegistered = false
    private var microphoneForeground = false
    private val screenWakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            val action = intent?.action ?: return
            if (action != Intent.ACTION_USER_PRESENT && action != Intent.ACTION_SCREEN_ON) return
            if (AutoRecoveryPreferences.isAutoStandbyPreferred(applicationContext) &&
                status.value.standbyMode == StandbyMode.NONE
            ) {
                startStandaloneStandby()
            }
            StandaloneAgentHost.triggerAutoReconnectIfEligible(applicationContext, reason = action)
        }
    }

    internal fun configureServiceInfo(info: AccessibilityServiceInfo): AccessibilityServiceInfo = info.apply {
        eventTypes = eventTypes or AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            flags = flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        runCatching {
            serviceInfo = serviceInfo?.let(::configureServiceInfo)
        }
        Log.i(TAG, "Screen capture service connected")
        stopSharing()
        instance = this
        SeamlessRecoveryCoordinator.resetSelfHealCounter(applicationContext)
        registerScreenWakeReceiver()
        capsuleController?.destroy()
        capsuleController = EdgeCapsuleOverlayController(this, scope)
        if (AutoRecoveryPreferences.isAutoStandbyPreferred(applicationContext)) {
            startStandaloneStandby()
        } else {
            status.value = SharingState(connected = true)
        }
        StandaloneAgentHost.ensureUsbWatcher(applicationContext)
        StandaloneAgentHost.ensureBluetoothWatcher(applicationContext)
        StandaloneAgentHost.triggerAutoReconnectIfEligible(applicationContext, reason = "service_connected")
        runCatching {
            val secrets = com.obot.app.api.OpenApiServiceHost.secretStoreFactory?.invoke(applicationContext)
                ?: com.obot.app.agent.AndroidKeystoreSecretStore(applicationContext)
            com.obot.app.api.OpenApiServiceHost.sync(
                applicationContext,
                com.obot.app.agent.LocalAgentStore(applicationContext, secrets),
            )
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val cls = event.className?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        if (isIgnorableStateEvent(pkg, cls)) return
        if (cls != null) {
            currentWindowIdentity = ActiveWindowIdentity(packageName = pkg, activityClassName = cls)
        }
        updateCaptureSecurityOnWindowEvent(pkg, cls)
    }

    private fun updateCaptureSecurityOnWindowEvent(pkg: String, cls: String?) {
        synchronized(secureTransitionLock) {
            val state = secureCaptureState
            when (val transition = resolveSecureCaptureTransition(state, pkg, cls)) {
                is SecureCaptureTransition.BindActivityClass ->
                    secureCaptureState = state.copy(window = transition.window)
                SecureCaptureTransition.Clear -> clearLastCaptureSecureLocked()
                SecureCaptureTransition.None -> Unit
            }
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        // 控机保活唤醒锁随服务销毁一并释放，避免停用后长亮泄漏（t0151 f0004）。
        runCatching { com.obot.app.agent.StandaloneAgentHost.releaseKeepAwakeLock() }
        observedWindowsHook = null
        unregisterScreenWakeReceiver()
        capsuleController?.destroy()
        capsuleController = null
        if (instance === this) {
            stopSharing()
            com.obot.app.api.OpenApiServiceHost.stop()
            instance = null
            status.value = SharingState()
        }
        scope.cancel()
        screenshotExecutor.shutdown()
        super.onDestroy()
    }

    private fun registerScreenWakeReceiver() {
        unregisterScreenWakeReceiver()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        val registered = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenWakeReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenWakeReceiver, filter)
            }
        }.isSuccess
        screenWakeReceiverRegistered = registered
    }

    private fun unregisterScreenWakeReceiver() {
        if (!screenWakeReceiverRegistered) return
        screenWakeReceiverRegistered = false
        runCatching { unregisterReceiver(screenWakeReceiver) }
    }

    internal fun canShowControls(): Boolean = controls.isEnabled()

    internal fun canCaptureNow(): Boolean = canCapture()

    internal data class SecureWindowToken(
        val packageName: String?,
        val windowId: Int?,
        val activityClassName: String?,
        val transitionEpoch: Long = 0L,
    ) {
        /** 仅当切窗纪元推进或非空标识字段真实变更时判为离开受保护窗口，避免瞬态空字段误清零。 */
        internal fun hasTransitionedTo(live: SecureWindowToken): Boolean {
            if (live.transitionEpoch != transitionEpoch) return true
            val pkgChanged = packageName != null && live.packageName != null && packageName != live.packageName
            val winChanged = windowId != null && live.windowId != null && windowId != live.windowId
            val clsChanged = activityClassName != null && live.activityClassName != null && activityClassName != live.activityClassName
            return pkgChanged || winChanged || clsChanged
        }
    }

    private data class ActiveWindowIdentity(
        val packageName: String? = null,
        val activityClassName: String? = null,
    )

    @Volatile
    private var currentWindowIdentity: ActiveWindowIdentity = ActiveWindowIdentity()

    @Volatile
    private var secureCaptureState: SecureCaptureState = SecureCaptureState()
    private val secureTransitionEpoch = AtomicLong(0L)
    private val secureTransitionLock = Any()

    private fun isIgnorableStateEvent(pkg: String, cls: String?): Boolean {
        if (pkg.contains("inputmethod", ignoreCase = true)) return true
        if (cls == null) return false
        return cls.startsWith("android.widget.") ||
            cls.startsWith("android.view.") ||
            cls.startsWith("android.inputmethodservice.") ||
            cls.contains("Toast", ignoreCase = true)
    }

    private fun clearLastCaptureSecure() {
        synchronized(secureTransitionLock) {
            clearLastCaptureSecureLocked()
        }
    }

    private fun clearLastCaptureSecureLocked() {
        val nextEpoch = secureTransitionEpoch.incrementAndGet()
        secureCaptureState = SecureCaptureState(secure = false, window = null, transitionEpoch = nextEpoch)
    }

    private fun markCaptureSecure(token: SecureWindowToken) {
        synchronized(secureTransitionLock) {
            if (token.transitionEpoch == secureTransitionEpoch.get()) {
                secureCaptureState = SecureCaptureState(
                    secure = true,
                    window = token,
                    transitionEpoch = token.transitionEpoch,
                )
            }
        }
    }

    internal fun currentSecureWindowToken(): SecureWindowToken {
        val active = currentActiveWindow()
        var pkg = active?.packageName?.takeIf { it.isNotEmpty() }
        var winId = active?.windowId?.takeIf { it >= 0 }
        if (pkg == null || winId == null) {
            val fallbackRoot = rootInActiveWindow
            if (fallbackRoot != null) {
                try {
                    val rootPkg = fallbackRoot.packageName?.toString()?.takeIf { it.isNotEmpty() }
                    val rootWinId = fallbackRoot.windowId.takeIf { it >= 0 }
                    if (pkg == null && rootPkg != null) {
                        pkg = rootPkg
                        winId = rootWinId ?: winId
                    } else if (winId == null) {
                        winId = rootWinId
                    }
                } finally {
                    fallbackRoot.safeRecycle()
                }
            }
        }
        val identity = currentWindowIdentity
        val cls = if (pkg != null && pkg == identity.packageName) identity.activityClassName else null
        return SecureWindowToken(
            packageName = pkg,
            windowId = winId,
            activityClassName = cls,
            transitionEpoch = secureTransitionEpoch.get(),
        )
    }

    /**
     * 最近一次按需捕获是否为受保护窗口（FLAG_SECURE），供观测面独立布尔字段回读。
     * 成功捕获或窗口/Activity 发生真实切换后永久清除；同窗内动态文本/倒计时刷新不清除。
     */
    internal fun isLastCaptureSecure(): Boolean {
        val state = secureCaptureState
        if (!state.secure) return false
        val captured = state.window ?: return true
        val live = currentSecureWindowToken()
        if (captured.hasTransitionedTo(live)) {
            synchronized(secureTransitionLock) {
                if (secureCaptureState === state) {
                    clearLastCaptureSecureLocked()
                }
            }
            return false
        }
        return true
    }

    private fun currentActiveWindow(): ObservedWindow? {
        observedWindowsHook?.invoke()?.let { list ->
            return ObservationIndexer.selectActiveWindow(list)
        }
        val mapped = windows.orEmpty().mapNotNull { w ->
            val root = w.root ?: return@mapNotNull null
            val pkg = root.packageName?.toString().orEmpty()
            val wid = w.id
            root.safeRecycle()
            ObservedWindow(w.type, w.isActive, pkg, emptyList(), windowId = wid)
        }
        return ObservationIndexer.selectActiveWindow(mapped)
    }

    internal fun isDeviceLocked(): Boolean = keyguard.isKeyguardLocked || !power.isInteractive

    internal fun onDemandCaptureCount(): Long = onDemandCaptureCounter.get()

    /**
     * 独立助手低功耗待命（闭眼休眠）：
     * 无需电脑配对、无需局域网 Wi-Fi，不启动任何定时截图协程，空闲期严格零截图。
     */
    internal fun startStandaloneStandby() {
        // 通知是必选提醒项但不硬卡基础运行（t0179）：未授权时仍进入待命，
        // 状态文案保留未授权提示，用户授权后恢复正常待命文案。
        AutoRecoveryPreferences.setAutoStandbyPreferred(applicationContext, true)
        SeamlessRecoveryCoordinator.resetSelfHealCounter(applicationContext)
        showForeground(standalone = true)
        status.value = SharingState(
            connected = true,
            sharing = true,
            standbyMode = StandbyMode.STANDALONE,
            message = standbyMessage(),
            onDemandCaptures = onDemandCaptureCounter.get(),
        )
    }

    private fun standbyMessage(): String = if (canShowControls()) {
        "独立待命中（闭眼休眠）"
    } else {
        "独立待命中（闭眼休眠）· 未允许通知：停止通知不可见，请在设置中允许通知"
    }

    /** 已在待命时按当前通知授权重算状态文案；不在待命不做任何事。 */
    internal fun refreshStandbyMessage() {
        val current = status.value
        if (current.standbyMode != StandbyMode.STANDALONE) return
        val expected = standbyMessage()
        if (current.message != expected) {
            status.value = current.copy(message = expected)
        }
    }

    internal var onDemandShotHook: (((CaptureShotResult) -> Unit) -> Unit)? = null
    internal var onDemandBitmapHook: (() -> Bitmap?)? = null
    internal var observedWindowsHook: (() -> List<ObservedWindow>)? = null

    /** 仅在本地任务步内显式调用的单次按需截图，按短边压缩但保留原始屏幕宽高元数据，不做轮询。 */
    internal fun captureOnDemandShot(
        timeoutMs: Long = CAPTURE_TIMEOUT_MS,
        maxShortSidePx: Int = AgentConfig.DEFAULT_CAPTURE_SHORT_SIDE,
        jpegQuality: Int = ScreenshotScalePolicy.DEFAULT_JPEG_QUALITY,
    ): CaptureShotResult {
        val result = captureOnDemandShotInternal(timeoutMs, maxShortSidePx, jpegQuality)
        when (result) {
            is CaptureShotResult.Success -> clearLastCaptureSecure()
            is CaptureShotResult.SecureBlocked -> {
                val token = result.windowToken ?: currentSecureWindowToken()
                val normalized = if (result.windowToken == null) {
                    CaptureShotResult.SecureBlocked(token)
                } else {
                    result
                }
                markCaptureSecure(token)
                return normalized
            }
            else -> Unit
        }
        return result
    }

    private fun captureOnDemandShotInternal(
        timeoutMs: Long = CAPTURE_TIMEOUT_MS,
        maxShortSidePx: Int = AgentConfig.DEFAULT_CAPTURE_SHORT_SIDE,
        jpegQuality: Int = ScreenshotScalePolicy.DEFAULT_JPEG_QUALITY,
    ): CaptureShotResult {
        if (!canCapture()) return CaptureShotResult.Failed("屏幕已锁定或熄屏")
        val captureToken = currentSecureWindowToken()
        val latch = CountDownLatch(1)
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        var outcome: CaptureShotResult = CaptureShotResult.Failed("截图超时")
        val hook = onDemandShotHook
        val bitmapHook = onDemandBitmapHook
        when {
            hook != null -> {
                hook { result ->
                    if (!timedOut.get()) {
                        if (result is CaptureShotResult.Success) {
                            val count = onDemandCaptureCounter.incrementAndGet()
                            status.update { it.copy(onDemandCaptures = count) }
                        }
                        outcome = if (result is CaptureShotResult.SecureBlocked && result.windowToken == null) {
                            CaptureShotResult.SecureBlocked(captureToken)
                        } else {
                            result
                        }
                    }
                    latch.countDown()
                }
            }
            bitmapHook != null -> {
                outcome = completeOnDemandBitmapShot(
                    bitmap = bitmapHook(),
                    maxShortSidePx = maxShortSidePx,
                    jpegQuality = jpegQuality,
                    active = !timedOut.get(),
                    captureToken = captureToken,
                )
                latch.countDown()
            }
            else -> {
                val captureAction = {
                    takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        screenshotExecutor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(result: ScreenshotResult) {
                                val captured = captureFromScreenshot(result, active = !timedOut.get())
                                outcome = completeOnDemandBitmapShot(
                                    bitmap = captured,
                                    maxShortSidePx = maxShortSidePx,
                                    jpegQuality = jpegQuality,
                                    active = !timedOut.get(),
                                    captureToken = captureToken,
                                )
                                latch.countDown()
                            }

                            override fun onFailure(errorCode: Int) {
                                outcome = classifyScreenshotError(errorCode, captureToken)
                                latch.countDown()
                            }
                        },
                    )
                    latch.await(timeoutMs, TimeUnit.MILLISECONDS)
                }
                val awaited = capsuleController?.withTemporarilyHiddenForCapture(captureAction)
                    ?: captureAction()
                if (!awaited) {
                    timedOut.set(true)
                    return CaptureShotResult.Failed("无障碍截图超时")
                }
                return outcome
            }
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            timedOut.set(true)
            return CaptureShotResult.Failed("无障碍截图超时")
        }
        return outcome
    }

    private fun completeOnDemandBitmapShot(
        bitmap: Bitmap?,
        maxShortSidePx: Int,
        jpegQuality: Int,
        active: Boolean,
        captureToken: SecureWindowToken,
    ): CaptureShotResult {
        if (bitmap == null) return CaptureShotResult.Failed("当前画面无法解码")
        return try {
            val encoded = encodeBitmapForOnDemand(bitmap, maxShortSidePx, jpegQuality)
                ?: return CaptureShotResult.Failed("当前画面编码失败")
            if (ScreenshotScalePolicy.isAllBlackContent(encoded.contentSample)) {
                return CaptureShotResult.SecureBlocked(captureToken)
            }
            if (!active) return CaptureShotResult.Failed("截图超时")
            val count = onDemandCaptureCounter.incrementAndGet()
            status.update { it.copy(onDemandCaptures = count) }
            CaptureShotResult.Success(
                jpegBase64 = Base64.encodeToString(encoded.jpeg, Base64.NO_WRAP),
                digest = ScreenshotScalePolicy.sha256Hex(encoded.jpeg),
                capturedAtMs = SystemClock.elapsedRealtime(),
                width = encoded.screenWidth,
                height = encoded.screenHeight,
                contentSample = encoded.contentSample,
            )
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    internal fun classifyScreenshotError(
        errorCode: Int,
        capturedToken: SecureWindowToken? = currentSecureWindowToken(),
    ): CaptureShotResult = when (errorCode) {
        ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> CaptureShotResult.RateLimited
        ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> CaptureShotResult.SecureBlocked(capturedToken)
        else -> CaptureShotResult.Failed("无障碍截图失败($errorCode)")
    }

    internal fun stopSharing(message: String = "未待命") {
        microphoneForeground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        controls.hide()
        status.value = SharingState(
            connected = instance === this,
            sharing = false,
            standbyMode = StandbyMode.NONE,
            message = message,
            onDemandCaptures = onDemandCaptureCounter.get(),
        )
    }

    /**
     * 手机麦采集期间把无障碍前台服务切换为 microphone 类型；待命态采集结束降级回 specialUse，
     * 非待命态采集结束直接退出前台并移除通知。
     * Android 11+ 后台进程只有在 microphone 类型前台服务运行中才能拿到可用录音流。
     * 返回切换是否成功；失败时记录诊断，调用方应据此给出明确失败文案。
     */
    internal fun setMicrophoneForeground(active: Boolean): Boolean {
        if (active == microphoneForeground) return true
        val previous = microphoneForeground
        // 必须先更新类型标记，startForeground 才会使用本次请求的 microphone 类型。
        microphoneForeground = active
        return try {
            if (!active && status.value.standbyMode == StandbyMode.NONE) {
                // 非待命纯手机麦采集结束：退出前台并移除常驻通知，不残留「画面共享」通知。
                stopForeground(STOP_FOREGROUND_REMOVE)
                controls.hide()
            } else {
                showForeground(standalone = status.value.standbyMode == StandbyMode.STANDALONE)
            }
            true
        } catch (error: RuntimeException) {
            microphoneForeground = previous
            Log.w(
                TAG,
                "setMicrophoneForeground($active) failed: ${error.javaClass.simpleName}: ${error.message}",
            )
            false
        }
    }

    private fun showForeground(standalone: Boolean) {
        val notification = controls.build(standalone)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(SharingNotification.ID, notification, foregroundServiceType(microphoneForeground))
        } else {
            startForeground(SharingNotification.ID, notification)
        }
    }

    private fun canCapture(): Boolean = shouldCapture(power.isInteractive, keyguard.isKeyguardLocked)

    internal fun encodeBitmapForOnDemand(
        bitmap: Bitmap,
        maxShortSidePx: Int = AgentConfig.DEFAULT_CAPTURE_SHORT_SIDE,
        jpegQuality: Int = ScreenshotScalePolicy.DEFAULT_JPEG_QUALITY,
    ): JpegFrame? = ScreenshotScalePolicy.encodeByShortSide(bitmap, maxShortSidePx, jpegQuality)

    companion object {
        private const val TAG = "ObotScreen"

        internal fun shouldCapture(isInteractive: Boolean, isKeyguardLocked: Boolean): Boolean =
            isInteractive && !isKeyguardLocked
        private const val CAPTURE_TIMEOUT_MS = 4_000L
        private const val ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT = 3
        private const val ERROR_TAKE_SCREENSHOT_SECURE_WINDOW = 6

        /** 前台服务类型：待命保活始终 specialUse，手机麦采集期间叠加 microphone。 */
        internal fun foregroundServiceType(microphone: Boolean): Int =
            if (microphone) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
        private val status = MutableStateFlow(SharingState())
        internal val state = status.asStateFlow()
        internal var instance: ObotAccessibilityService? = null
            private set
    }
}
