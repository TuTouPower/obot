package com.obot.app.agent

// BLE OTA 协调器（t0198 自 StandaloneAgentHost 拆出）：内置/手动升级入口、
// 预留互斥、传输执行与结果收口。外设活链路构件（createLiveOtaTransport）仍由宿主提供。
import android.content.Context
import android.util.Log
import com.obot.app.bridge.AssetBundledFirmwareSource
import com.obot.app.bridge.BleOtaClient
import com.obot.app.bridge.BleOtaGatt
import com.obot.app.bridge.BundledFirmwareImage
import com.obot.app.bridge.BundledFirmwareLoader
import com.obot.app.bridge.BundledFirmwareManifestParser
import com.obot.app.bridge.BundledFirmwareManifests
import com.obot.app.bridge.BundledFirmwareSource
import com.obot.app.bridge.HidLinkException
import com.obot.app.bridge.OtaImageValidator
import com.obot.app.bridge.OtaPhase
import com.obot.app.bridge.OtaTransport
import com.obot.app.bridge.OtaUpgradeOutcome
import com.obot.app.bridge.ValidatedOtaImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean

internal class OtaUpgradeCoordinator(
    private val otaFlow: MutableStateFlow<OtaUiState>,
    private val otaRunning: AtomicBoolean,
    private val otaCancelled: AtomicBoolean,
    private val executionLock: Any,
    private val taskRunning: AtomicBoolean,
    private val atomicRunning: AtomicBoolean,
    private val scope: CoroutineScope,
    private val updatePeripheral: ((PeripheralStatusSnapshot) -> PeripheralStatusSnapshot) -> Unit,
    private val peripheralBoardProfile: () -> String,
    private val appContextProvider: () -> Context?,
    private val createTransport: (Context) -> OtaTransport,
) {
    @Volatile
    internal var otaTransportFactory: ((Context) -> OtaTransport)? = null

    @Volatile
    internal var testBundledFirmwareSource: BundledFirmwareSource? = null

    fun selectOtaFirmware(fileName: String, input: java.io.InputStream): Result<ValidatedOtaImage> {
        if (otaRunning.get()) {
            return Result.failure(IllegalStateException("无线升级正在进行中，无法更换固件包"))
        }
        return runCatching {
            OtaImageValidator.validate(fileName, input)
        }.onSuccess { image ->
            val verLabel = image.embeddedVersion?.let { "版本 $it ｜ " } ?: ""
            val shaShort = image.sha256Hex.take(12)
            otaFlow.value = OtaUiState(
                active = false,
                selectedImage = image,
                selectedSummary = "已校验：${image.fileName} ｜ ${verLabel}${image.sizeBytes / 1024} KB ｜ SHA-256: $shaShort…",
                statusMessage = "固件镜像校验通过，可开始无线升级。",
                errorMessage = null,
            )
        }.onFailure { err ->
            val msg = err.message ?: "固件校验失败"
            otaFlow.update {
                it.copy(
                    active = false,
                    selectedImage = null,
                    selectedSummary = "校验未通过：$msg",
                    statusMessage = "",
                    errorMessage = msg,
                )
            }
        }
    }

    fun reportOtaSelectionError(reason: String) {
        if (otaRunning.get()) return
        otaFlow.update {
            it.copy(
                active = false,
                selectedImage = null,
                selectedSummary = "校验未通过：$reason",
                statusMessage = "",
                errorMessage = reason,
            )
        }
    }

    fun abortOtaUpgrade() {
        otaCancelled.set(true)
        otaFlow.update { it.copy(statusMessage = "正在中止无线升级…") }
    }

    /** 读取 APK 内置配套固件清单；缺失或损坏时不阻断现有手动升级入口。 */
    fun refreshBundledFirmware(context: Context) {
        val loaded = runCatching { resolveBundledFirmwareSource(context).loadManifests() }
        otaFlow.update {
            it.copy(
                bundledManifests = loaded.getOrNull()?.profiles ?: emptyMap(),
                bundledError = loaded.exceptionOrNull()?.let { error ->
                    "内置固件资产不可用：${error.message ?: error.javaClass.simpleName}"
                },
            )
        }
    }

    private fun resolveBundledFirmwareSource(context: Context): BundledFirmwareSource =
        testBundledFirmwareSource ?: AssetBundledFirmwareSource(context.applicationContext)

    internal fun installTestBundledFirmwareSource(source: BundledFirmwareSource) {
        testBundledFirmwareSource = source
        otaFlow.update { it.copy(bundledManifests = emptyMap(), bundledError = null) }
    }

    internal fun installTestBundledFirmware(manifestJson: String, imageBytes: ByteArray) {
        installTestBundledFirmware(BundledFirmwareManifestParser.parse(manifestJson), imageBytes)
    }

    internal fun installTestBundledFirmware(manifests: BundledFirmwareManifests, imageBytes: ByteArray) {
        testBundledFirmwareSource = object : BundledFirmwareSource {
            override fun loadManifests(): BundledFirmwareManifests = manifests
            override fun openImage(fileName: String): java.io.InputStream = ByteArrayInputStream(imageBytes)
        }
        otaFlow.update { it.copy(bundledManifests = manifests.profiles, bundledError = null) }
    }

    /** 免选文件的一键内置固件升级；资产校验全部通过后才进入 OTA 状态机。 */
    fun startBundledOtaUpgrade(
        context: Context,
        windowBytes: Int = BleOtaGatt.DEFAULT_WINDOW_BYTES,
        useWriteWithoutResponse: Boolean = true,
    ): Boolean {
        val appContext = context.applicationContext
        // 先预留升级名额（与手动路径互斥），再在 IO 线程异步读取并校验内置镜像，
        // 调用方（主线程点击）不会被读包与 SHA-256 计算同步阻塞。
        val rejection = tryReserveOtaUpgrade()
        if (rejection != null) {
            if (rejection.isNotEmpty()) {
                otaFlow.update { it.copy(errorMessage = rejection) }
            }
            return false
        }
        // 预留成功即复位中止标志：空闲期误触中止不应污染本次升级（加载中中止会重新置位）。
        otaCancelled.set(false)
        otaFlow.update {
            it.copy(
                active = true,
                phase = OtaPhase.PREPARING,
                progressPercent = 0,
                statusMessage = "正在校验内置配套固件…",
                errorMessage = null,
            )
        }
        scope.launch {
            val loaded = runCatching {
                BundledFirmwareLoader.load(resolveBundledFirmwareSource(appContext), peripheralBoardProfile())
            }
            val bundle: BundledFirmwareImage? = loaded.getOrNull()
            if (bundle == null) {
                // 消费加载期间的中止标志，避免残留到下一次升级误判取消。
                otaCancelled.set(false)
                synchronized(executionLock) { otaRunning.set(false) }
                val error = loaded.exceptionOrNull()
                val reason = error?.message ?: error?.javaClass?.simpleName ?: "未知错误"
                val message = if (reason.startsWith("内置")) reason else "内置固件不可用：$reason"
                otaFlow.update {
                    it.copy(
                        active = false,
                        phase = OtaPhase.FAILED,
                        progressPercent = 0,
                        statusMessage = "",
                        errorMessage = message,
                        bundledError = message,
                    )
                }
                return@launch
            }
            otaFlow.update { it.copy(bundledError = null) }
            // getAndSet 消费中止标志：取消收口后复位，避免下一次内置升级被残留标志误取消。
            if (otaCancelled.getAndSet(false)) {
                synchronized(executionLock) { otaRunning.set(false) }
                applyOtaOutcome(OtaUpgradeOutcome.Cancelled)
                return@launch
            }
            launchReservedOtaUpgrade(
                context = appContext,
                image = bundle.image,
                startMessage = "准备内置配套固件 v${bundle.manifest.version} 无线升级…",
                windowBytes = windowBytes,
                useWriteWithoutResponse = useWriteWithoutResponse,
                expectedBoardProfile = bundle.manifest.boardProfile,
            )
        }
        return true
    }

    fun startOtaUpgrade(
        context: Context,
        windowBytes: Int = BleOtaGatt.DEFAULT_WINDOW_BYTES,
        useWriteWithoutResponse: Boolean = true,
    ): Boolean {
        val image = otaFlow.value.selectedImage ?: run {
            otaFlow.update { it.copy(errorMessage = "请先选择并校验有效的 ESP32-S3 固件包") }
            return false
        }
        return launchOtaUpgrade(
            context = context,
            image = image,
            startMessage = "准备无线升级所选固件…",
            windowBytes = windowBytes,
            useWriteWithoutResponse = useWriteWithoutResponse,
        )
    }

    /** 预留升级名额：null=已预留，空串=已有升级在途，其他非空=拒绝原因。 */
    private fun tryReserveOtaUpgrade(): String? = synchronized(executionLock) {
        when {
            taskRunning.get() || atomicRunning.get() -> "当前有任务或原子操作正在执行，请先停止后再升级固件"
            otaRunning.get() -> ""
            else -> {
                otaRunning.set(true)
                null
            }
        }
    }

    private fun launchOtaUpgrade(
        context: Context,
        image: ValidatedOtaImage,
        startMessage: String,
        windowBytes: Int,
        useWriteWithoutResponse: Boolean,
    ): Boolean {
        val rejection = tryReserveOtaUpgrade()
        if (rejection != null) {
            if (rejection.isNotEmpty()) {
                otaFlow.update { it.copy(errorMessage = rejection) }
            }
            return false
        }
        return launchReservedOtaUpgrade(
            context = context,
            image = image,
            startMessage = startMessage,
            windowBytes = windowBytes,
            useWriteWithoutResponse = useWriteWithoutResponse,
        )
    }

    private fun launchReservedOtaUpgrade(
        context: Context,
        image: ValidatedOtaImage,
        startMessage: String,
        windowBytes: Int,
        useWriteWithoutResponse: Boolean,
        expectedBoardProfile: String? = null,
    ): Boolean {
        val appContext = context.applicationContext
        otaCancelled.set(false)
        otaFlow.update {
            it.copy(
                active = true,
                phase = OtaPhase.PREPARING,
                progressPercent = 0,
                statusMessage = startMessage,
                errorMessage = null,
            )
        }
        scope.launch {
            runOtaUpgradeBlocking(
                appContext = appContext,
                image = image,
                windowBytes = windowBytes,
                useWriteWithoutResponse = useWriteWithoutResponse,
                expectedBoardProfile = expectedBoardProfile,
            )
        }
        return true
    }

    internal fun runOtaUpgradeBlocking(
        appContext: Context,
        image: ValidatedOtaImage,
        windowBytes: Int = BleOtaGatt.DEFAULT_WINDOW_BYTES,
        useWriteWithoutResponse: Boolean = true,
        expectedBoardProfile: String? = null,
    ): OtaUpgradeOutcome {
        return try {
            val startedAtMs = android.os.SystemClock.elapsedRealtime()
            var transferLogged = false
            Log.i(
                TAG,
                "OTA start ver=${image.embeddedVersion ?: "?"} size=${image.sizeBytes} window=$windowBytes writeNoResp=$useWriteWithoutResponse",
            )
            val otaTransport = otaTransportFactory?.invoke(appContext)
                ?: createTransport(appContext)
            val outcome = BleOtaClient(otaTransport).upgrade(
                image = image,
                windowBytes = windowBytes,
                useWriteWithoutResponse = useWriteWithoutResponse,
                expectedBoardProfile = expectedBoardProfile,
                onProgress = { progress ->
                    if (!transferLogged && progress.phase == OtaPhase.REBOOTING) {
                        transferLogged = true
                        val transferMs = android.os.SystemClock.elapsedRealtime() - startedAtMs
                        Log.i(TAG, "OTA transfer+flash complete in ${transferMs}ms")
                    }
                    val pct = if (progress.totalBytes > 0) {
                        (progress.sentBytes * 100L / progress.totalBytes).toInt().coerceIn(0, 100)
                    } else 0
                    otaFlow.update {
                        it.copy(
                            active = true,
                            phase = progress.phase,
                            progressPercent = pct,
                            statusMessage = progress.message,
                            errorMessage = null,
                        )
                    }
                },
                isCancelled = { otaCancelled.get() },
            )
            val elapsedMs = android.os.SystemClock.elapsedRealtime() - startedAtMs
            Log.i(TAG, "OTA finished in ${elapsedMs}ms: $outcome")
            applyOtaOutcome(outcome)
            outcome
        } catch (err: Exception) {
            val reason = err.message ?: err.javaClass.simpleName
            Log.w(TAG, "OTA failed: $reason")
            val outcome = OtaUpgradeOutcome.Failed(reason)
            applyOtaOutcome(outcome)
            outcome
        } finally {
            otaCancelled.set(false)
            synchronized(executionLock) {
                otaRunning.set(false)
            }
        }
    }

    private fun applyOtaOutcome(outcome: OtaUpgradeOutcome) {
        when (outcome) {
            is OtaUpgradeOutcome.Succeeded -> {
                updatePeripheral {
                    it.copy(
                        fwVersion = outcome.after.version,
                        boardProfile = outcome.after.boardProfile.takeIf { profile -> profile.isNotBlank() } ?: it.boardProfile,
                        otaSlot = outcome.after.slot,
                        otaState = outcome.after.state,
                        otaRollbackDetected = outcome.after.rollbackDetected,
                        otaLastInvalidSlot = outcome.after.lastInvalidSlot,
                    )
                }
                otaFlow.update {
                    it.copy(
                        active = false,
                        phase = OtaPhase.COMPLETED,
                        progressPercent = 100,
                        statusMessage = "升级成功：已切换至 ${outcome.after.slot}（版本 ${outcome.after.version}）并完成自检。",
                        errorMessage = null,
                    )
                }
            }
            is OtaUpgradeOutcome.RolledBack -> {
                updatePeripheral {
                    it.copy(
                        fwVersion = outcome.after.version,
                        boardProfile = outcome.after.boardProfile.takeIf { profile -> profile.isNotBlank() } ?: it.boardProfile,
                        otaSlot = outcome.after.slot,
                        otaState = outcome.after.state,
                        otaRollbackDetected = outcome.after.rollbackDetected,
                        otaLastInvalidSlot = outcome.after.lastInvalidSlot,
                    )
                }
                otaFlow.update {
                    it.copy(
                        active = false,
                        phase = OtaPhase.ROLLED_BACK,
                        progressPercent = 0,
                        statusMessage = outcome.reason,
                        errorMessage = outcome.reason,
                    )
                }
            }
            is OtaUpgradeOutcome.Cancelled -> otaFlow.update {
                it.copy(
                    active = false,
                    phase = OtaPhase.CANCELLED,
                    progressPercent = 0,
                    statusMessage = "已取消无线升级，原分区保持不变。",
                    errorMessage = null,
                )
            }
            is OtaUpgradeOutcome.Failed -> otaFlow.update {
                it.copy(
                    active = false,
                    phase = OtaPhase.FAILED,
                    statusMessage = "升级失败：${outcome.reason}",
                    errorMessage = outcome.reason,
                )
            }
        }
    }

    internal fun installTestOtaTransport(factory: ((Context) -> OtaTransport)?) {
        otaTransportFactory = factory
    }

    private companion object {
        const val TAG = "ObotStandalone"
    }

}
