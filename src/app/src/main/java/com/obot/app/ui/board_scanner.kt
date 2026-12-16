package com.obot.app.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper

/** 扫描无法给出候选时的真实原因；调用方必须显式回显，不能伪装成「未发现设备」。 */
internal enum class BoardScanFailure {
    BLUETOOTH_UNAVAILABLE,
    BLUETOOTH_OFF,
    PERMISSION_DENIED,
    LOCATION_SERVICES_OFF,
    START_FAILED,
    ALREADY_STARTED,
    REGISTRATION_FAILED,
    INTERNAL_ERROR,
    FEATURE_UNSUPPORTED,
    ;

    fun userMessage(): String = when (this) {
        BLUETOOTH_UNAVAILABLE -> "本机没有蓝牙硬件：无法扫描或配对 obot 设备。"
        BLUETOOTH_OFF -> "手机蓝牙未开启：请先打开蓝牙后重试。"
        PERMISSION_DENIED -> "蓝牙扫描权限被拒绝：请允许「${BlePermissions.scanPermissionLabel()}」权限后重试。"
        LOCATION_SERVICES_OFF -> "定位服务未开启：Android 11 扫描蓝牙需要先开启系统定位。"
        START_FAILED -> "蓝牙扫描启动失败：请重试。"
        ALREADY_STARTED -> "蓝牙扫描已被其他应用占用：请关闭其他扫描应用或关闭再打开蓝牙后重试。"
        REGISTRATION_FAILED -> "蓝牙扫描注册失败：请关闭再重新打开蓝牙后重试。"
        INTERNAL_ERROR -> "蓝牙扫描内部错误：请关闭再重新打开蓝牙后重试。"
        FEATURE_UNSUPPORTED -> "当前手机不支持低功耗蓝牙扫描：无法按信号选择设备。"
    }
}

/** 扫描驱动接缝：生产走 `BluetoothLeScanner`，测试注入以触发异步 `onScanFailed`。 */
internal interface BoardScanDriver {
    fun start(settings: ScanSettings, callback: ScanCallback)

    fun stop(callback: ScanCallback)

    class Android(private val scanner: BluetoothLeScanner) : BoardScanDriver {
        @SuppressLint("MissingPermission")
        override fun start(settings: ScanSettings, callback: ScanCallback) {
            scanner.startScan(null, settings, callback)
        }

        override fun stop(callback: ScanCallback) {
            runCatching { scanner.stopScan(callback) }
        }
    }
}

/**
 * 短扫 BLE 列表：只收集 `obot-*` 前缀板并按 RSSI 由强到弱返回，
 * 供扫码取消/无相机权限时按尾号选板。扫描窗口有界，结束即 stopScan。
 *
 * 无法给出候选时（无适配器、蓝牙关闭、权限撤销、无定位服务、注册失败、蓝牙中途关闭）
 * 必须通过 `onFailure` 回显真实原因，不能返回空列表伪装成「未发现设备」。
 * 前置条件在启动与窗口结束两处都复查，中途改系统状态也必须如实归因。
 */
internal class BoardBleScanner(
    private val context: Context,
    private val adapterProvider: () -> BluetoothAdapter? = {
        @Suppress("DEPRECATION")
        BluetoothAdapter.getDefaultAdapter()
    },
    private val driverFactory: (BluetoothAdapter) -> BoardScanDriver? = { adapter ->
        adapter.bluetoothLeScanner?.let(BoardScanDriver::Android)
    },
    private val locationEnabledProvider: () -> Boolean = {
        BlePermissions.locationServicesEnabled(context)
    },
    private val scanPermissionGrantedProvider: () -> Boolean = {
        BlePermissions.missing(context, BlePermissions.scan()).isEmpty()
    },
    private val handler: Handler = Handler(Looper.getMainLooper()),
    private val scanTimeoutMs: Long = DEFAULT_SCAN_MS,
) {
    private val found = LinkedHashMap<String, BoardCandidate>()
    private var driver: BoardScanDriver? = null
    private var callback: ScanCallback? = null
    private var onResult: ((List<BoardCandidate>) -> Unit)? = null
    private var onFailure: ((BoardScanFailure) -> Unit)? = null
    private var finishTask: Runnable? = null

    fun scan(
        onFailure: (BoardScanFailure) -> Unit,
        onResult: (List<BoardCandidate>) -> Unit,
    ) {
        stop()
        this.onFailure = onFailure
        this.onResult = onResult
        found.clear()
        val adapter = adapterProvider()
        if (adapter == null) {
            fail(BoardScanFailure.BLUETOOTH_UNAVAILABLE)
            return
        }
        blockedReason(adapter)?.let { failure ->
            fail(failure)
            return
        }
        val scanDriver = try {
            driverFactory(adapter)
        } catch (_: SecurityException) {
            fail(BoardScanFailure.PERMISSION_DENIED)
            return
        } catch (_: Exception) {
            fail(BoardScanFailure.START_FAILED)
            return
        }
        if (scanDriver == null) {
            fail(BoardScanFailure.START_FAILED)
            return
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        var failed = false
        val listener = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                record(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach(::record)
            }

            override fun onScanFailed(errorCode: Int) {
                failed = true
                fail(mapScanFailure(errorCode))
            }
        }
        driver = scanDriver
        callback = listener
        try {
            scanDriver.start(settings, listener)
        } catch (_: SecurityException) {
            fail(BoardScanFailure.PERMISSION_DENIED)
            return
        } catch (_: Exception) {
            fail(BoardScanFailure.START_FAILED)
            return
        }
        // 异步 onScanFailed 可能在 start 内同步触发；此时不得再挂超时任务。
        if (failed) return
        val task = Runnable { deliver() }
        finishTask = task
        handler.postDelayed(task, scanTimeoutMs)
    }

    fun stop() {
        finishTask?.let { handler.removeCallbacks(it) }
        finishTask = null
        val active = driver
        val listener = callback
        driver = null
        callback = null
        if (active != null && listener != null) {
            active.stop(listener)
        }
    }

    private fun record(result: ScanResult) {
        val name = (result.scanRecord?.deviceName ?: runCatching { result.device?.name }.getOrNull())
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: return
        if (!BoardCandidates.isCandidate(name)) return
        val address = runCatching { result.device?.address }.getOrNull().orEmpty()
        if (address.isBlank()) return
        val candidate = BoardCandidate(name = name, address = address, rssi = result.rssi)
        val existing = found[address.uppercase()]
        if (existing == null || candidate.rssi > existing.rssi) {
            found[address.uppercase()] = candidate
        }
    }

    /**
     * 扫描窗口结束时复查实时系统状态：中途关闭蓝牙、撤销扫描权限或关掉定位服务，
     * 都必须归因为真实原因，而不是回传空列表。
     */
    private fun deliver() {
        val listener = onResult ?: return
        val adapter = adapterProvider()
        val blocked = if (adapter == null) {
            BoardScanFailure.BLUETOOTH_UNAVAILABLE
        } else {
            blockedReason(adapter)
        }
        if (blocked != null) {
            fail(blocked)
            return
        }
        onResult = null
        onFailure = null
        stop()
        listener(BoardCandidates.rank(found.values.toList()))
    }

    /** 除适配器存在性外的扫描前置条件；每次调用都读实时状态，启动与窗口结束共用同一判定。 */
    private fun blockedReason(adapter: BluetoothAdapter): BoardScanFailure? = when {
        !adapter.isEnabled -> BoardScanFailure.BLUETOOTH_OFF
        !scanPermissionGrantedProvider() -> BoardScanFailure.PERMISSION_DENIED
        !locationEnabledProvider() -> BoardScanFailure.LOCATION_SERVICES_OFF
        else -> null
    }

    private fun fail(failure: BoardScanFailure) {
        val listener = onFailure
        onResult = null
        onFailure = null
        stop()
        listener?.invoke(failure)
    }

    private fun mapScanFailure(errorCode: Int): BoardScanFailure = when (errorCode) {
        ScanCallback.SCAN_FAILED_ALREADY_STARTED -> BoardScanFailure.ALREADY_STARTED
        ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> BoardScanFailure.REGISTRATION_FAILED
        ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED -> BoardScanFailure.FEATURE_UNSUPPORTED
        else -> BoardScanFailure.INTERNAL_ERROR
    }

    companion object {
        const val DEFAULT_SCAN_MS = 6_000L
    }
}
