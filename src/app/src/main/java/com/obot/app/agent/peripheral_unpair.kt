package com.obot.app.agent

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.obot.app.bridge.BleDeviceDiscovery
import com.obot.app.bridge.BleGattTransport
import com.obot.app.bridge.BleHidClient

/** 外设解绑结果：显式区分本机绑定是否已清、板端配对窗是否已重开。 */
data class PeripheralUnpairOutcome(
    val clearedLocalBond: Boolean,
    val boardWindowReopened: Boolean,
    val message: String,
)

internal enum class LocalBondClearResult {
    CLEARED,
    NOTHING_TO_CLEAR,
    FAILED,
}

/**
 * 外设解绑协调器（t0212）：
 * - 已连（BLE/USB）时先发 `unpair` 让板子清主人并重开配对窗，随后按有效蓝牙 MAC 或 `boardId`
 *   精确匹配并清除手机端系统蓝牙绑定与记忆地址，绝不吞错伪造未绑态；
 * - 已绑未连时以轻量 GATT 短连（跳过 HOGP 退让与脑裂恢复）尝试通知板子重开配对窗，
 *   随后清理本机蓝牙绑定与记忆地址并如实回报结果。
 */
internal object PeripheralUnpairCoordinator {
    private const val TAG = "ObotStandalone"
    internal const val OFFLINE_UNPAIR_CONNECT_TIMEOUT_MS = 2_500L

    @Volatile
    internal var systemBondRemover: ((Context, String?) -> Boolean)? = null

    @Volatile
    internal var offlineUnpairAttemptOverride: ((Context, String) -> Boolean)? = null

    fun resetForTest() {
        systemBondRemover = null
        offlineUnpairAttemptOverride = null
    }

    /** 校验并规范化 48 位蓝牙 MAC；非 MAC（如 `"usb:42"`）一律返回 null。 */
    internal fun normalizeBleMac(raw: String?): String? {
        val compact = raw?.trim().orEmpty().filterNot { it == ':' || it == '-' || it == ' ' }
        if (compact.length != 12 || !compact.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
            return null
        }
        if (compact.all { it == '0' } || compact.equals("FFFFFFFFFFFF", ignoreCase = true)) return null
        return compact.uppercase().chunked(2).joinToString(":")
    }

    fun unpairSnapshot(boardWindowReopened: Boolean): PeripheralStatusSnapshot = PeripheralStatusSnapshot(
        connected = false,
        linkSummary = if (boardWindowReopened) "已解除绑定，外设已重开配对窗" else "已清除本机绑定",
        blePaired = false,
        pairingWindowOpen = if (boardWindowReopened) true else null,
        pairingWindowRemainingSec = if (boardWindowReopened) 0 else null,
    )

    fun unpair(
        appContext: Context?,
        targetAddress: String?,
        boardId: String?,
        activeClient: BleHidClient?,
        activeAddress: String?,
        allowOfflineClear: Boolean,
        onFailure: (String) -> Unit,
        onTeardown: (PeripheralStatusSnapshot) -> Unit,
    ): PeripheralUnpairOutcome {
        if (activeClient != null) {
            val resolvedAddr = normalizeBleMac(targetAddress) ?: normalizeBleMac(activeAddress)
            return unpairConnected(
                client = activeClient,
                appContext = appContext,
                targetBleMac = resolvedAddr,
                boardId = boardId,
                onFailure = onFailure,
                onDisconnectedCleanup = { onTeardown(unpairSnapshot(boardWindowReopened = true)) },
            )
        }
        if (!allowOfflineClear || appContext == null) {
            return PeripheralUnpairOutcome(
                clearedLocalBond = false,
                boardWindowReopened = false,
                message = "外设未连接",
            )
        }
        return unpairDisconnected(
            appContext = appContext,
            targetBleMac = normalizeBleMac(targetAddress),
            boardId = boardId,
            onDisconnectedCleanup = { reopened -> onTeardown(unpairSnapshot(reopened)) },
        )
    }

    private fun unpairConnected(
        client: BleHidClient,
        appContext: Context?,
        targetBleMac: String?,
        boardId: String?,
        onFailure: (String) -> Unit,
        onDisconnectedCleanup: () -> Unit,
    ): PeripheralUnpairOutcome {
        val ok = try {
            client.unpair()
        } catch (e: Exception) {
            val detail = "解除绑定失败：${e.message ?: e.javaClass.simpleName}"
            Log.w(TAG, "unpairConnected failed: ${e.message}")
            onFailure(detail)
            return PeripheralUnpairOutcome(false, false, detail)
        }
        if (!ok) {
            val detail = "外设拒绝解除绑定"
            onFailure(detail)
            return PeripheralUnpairOutcome(false, false, detail)
        }
        onDisconnectedCleanup()
        val localResult = if (appContext != null) {
            clearLocalBondRecords(appContext, targetBleMac, boardId)
        } else {
            LocalBondClearResult.NOTHING_TO_CLEAR
        }
        val clearedLocal = localResult != LocalBondClearResult.FAILED
        val message = if (clearedLocal) {
            "已解除绑定，外设已重开配对窗。"
        } else {
            "板端已重开配对窗，但清除本机蓝牙绑定失败，请在系统蓝牙设置中手动取消配对。"
        }
        return PeripheralUnpairOutcome(clearedLocal, boardWindowReopened = true, message = message)
    }

    private fun unpairDisconnected(
        appContext: Context,
        targetBleMac: String?,
        boardId: String?,
        onDisconnectedCleanup: (boardWindowReopened: Boolean) -> Unit,
    ): PeripheralUnpairOutcome {
        val matchedMac = targetBleMac
            ?: resolveBleBondTargets(appContext, targetBleMac = null, boardId = boardId)
                ?.firstOrNull()?.address
                ?.let(::normalizeBleMac)
        var boardReopened = false
        if (!matchedMac.isNullOrBlank() && canAttemptBleUnpair(appContext)) {
            val attempt = offlineUnpairAttemptOverride ?: ::lightweightBleUnpair
            boardReopened = runCatching { attempt(appContext, matchedMac) }.getOrDefault(false)
        }
        onDisconnectedCleanup(boardReopened)
        val localResult = clearLocalBondRecords(appContext, matchedMac, boardId)
        val clearedLocal = localResult != LocalBondClearResult.FAILED
        val message = when {
            !clearedLocal -> "清除本机系统蓝牙绑定失败，请在系统蓝牙设置中手动取消配对。"
            boardReopened -> "已解除绑定，外设已重开配对窗。"
            else -> "已清除本机绑定；若板子未通电或未重开配对窗，换机时可长按实体键 8 秒清主人。"
        }
        return PeripheralUnpairOutcome(clearedLocal, boardReopened, message)
    }

    /** 轻量离线解绑短连：直接建 GATT 控制通道发 `unpair` 即关，跳过 HOGP 退让、脑裂恢复与绿点闪现。 */
    private fun lightweightBleUnpair(appContext: Context, mac: String): Boolean {
        val device = BleDeviceDiscovery(appContext).resolveDevice(mac) ?: return false
        val transport = BleGattTransport(appContext)
        val client = BleHidClient(transport)
        return try {
            if (!transport.connect(device, OFFLINE_UNPAIR_CONNECT_TIMEOUT_MS)) return false
            client.connect()
            client.unpair()
        } catch (e: Exception) {
            Log.w(TAG, "lightweightBleUnpair failed: ${e.message}")
            false
        } finally {
            runCatching { client.close() }
        }
    }

    @SuppressLint("MissingPermission")
    internal fun resolveBleBondTargets(
        appContext: Context,
        targetBleMac: String?,
        boardId: String?,
    ): List<BluetoothDevice>? {
        val candidates = try {
            BleDeviceDiscovery(appContext).bondedCandidates()
        } catch (e: SecurityException) {
            Log.w(TAG, "resolveBleBondTargets missing BLUETOOTH_CONNECT: ${e.message}")
            return null
        } catch (e: Exception) {
            Log.w(TAG, "resolveBleBondTargets failed: ${e.message}")
            return null
        }
        val cleanMac = normalizeBleMac(targetBleMac)
        if (cleanMac != null) {
            return candidates.filter { it.address.equals(cleanMac, ignoreCase = true) }
        }
        val cleanBoardId = boardId?.trim().orEmpty()
        if (cleanBoardId.isNotEmpty()) {
            return candidates.filter { dev ->
                val name = runCatching { dev.name }.getOrNull().orEmpty()
                name.equals(cleanBoardId, ignoreCase = true) ||
                    deriveBoardIdFromMac(dev.address.orEmpty()).equals(cleanBoardId, ignoreCase = true)
            }
        }
        return candidates
    }

    internal fun clearLocalBondRecords(
        appContext: Context,
        targetBleMac: String?,
        boardId: String? = null,
    ): LocalBondClearResult {
        val discovery = BleDeviceDiscovery(appContext)
        val cleanMac = normalizeBleMac(targetBleMac)
        val targets = resolveBleBondTargets(appContext, cleanMac, boardId)
        val custom = systemBondRemover
        if (custom != null) {
            val effectiveMac = cleanMac
                ?: targets?.firstOrNull()?.let { normalizeBleMac(it.address) }
            val removed = runCatching { custom(appContext, effectiveMac) }.onFailure {
                Log.w(TAG, "custom systemBondRemover threw: ${it.message}")
            }.getOrDefault(false)
            if (removed) {
                forgetMatchingAddresses(discovery, cleanMac, targets, boardId)
                return LocalBondClearResult.CLEARED
            }
            return if (targets != null && targets.isEmpty() && cleanMac == null) {
                forgetMatchingAddresses(discovery, null, emptyList(), boardId)
                LocalBondClearResult.NOTHING_TO_CLEAR
            } else {
                LocalBondClearResult.FAILED
            }
        }
        if (targets == null) {
            return LocalBondClearResult.FAILED
        }
        if (targets.isEmpty()) {
            forgetMatchingAddresses(discovery, cleanMac, emptyList(), boardId)
            return LocalBondClearResult.NOTHING_TO_CLEAR
        }
        var allRemoved = true
        for (device in targets) {
            val removed = try {
                val method = BluetoothDevice::class.java.getMethod("removeBond")
                (method.invoke(device) as? Boolean) == true
            } catch (e: Exception) {
                Log.w(TAG, "removeBond(${device.address}) failed: ${e.message}")
                false
            }
            if (!removed) allRemoved = false
        }
        if (allRemoved) {
            forgetMatchingAddresses(discovery, cleanMac, targets, boardId)
            return LocalBondClearResult.CLEARED
        }
        return LocalBondClearResult.FAILED
    }

    private fun forgetMatchingAddresses(
        discovery: BleDeviceDiscovery,
        cleanMac: String?,
        targets: List<BluetoothDevice>?,
        boardId: String? = null,
    ) {
        if (cleanMac != null) {
            runCatching { discovery.forget(cleanMac) }
            return
        }
        if (!targets.isNullOrEmpty()) {
            targets.forEach { dev -> runCatching { discovery.forget(dev.address) } }
            return
        }
        if (boardId.isNullOrBlank()) {
            runCatching { discovery.forget(null) }
        }
    }

    private fun canAttemptBleUnpair(appContext: Context): Boolean {
        val hasPerm = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) return false
        return runCatching {
            appContext.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
        }.getOrDefault(false)
    }
}
