package com.obot.app.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import com.obot.app.bridge.BleControlGatt

/**
 * 板面二维码载荷解析：兼容明文 MAC（大小写、`:`/`-`/无分隔符）与 `obot://` 参数格式。
 * 只接受合法的 48 位单播 MAC，其余一律拒绝，避免把任意文本当设备地址。
 */
internal data class PairingQrPayload(val address: String) {
    companion object {
        private const val MAC_HEX_LENGTH = 12
        private val PARAM_KEYS = setOf("mac", "addr", "address", "bt", "device")

        fun parse(raw: String?): PairingQrPayload? {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return null
            if (text.startsWith(URI_SCHEME, ignoreCase = true)) {
                val rest = text.substring(URI_SCHEME.length)
                val candidate = normalize(fromQuery(rest)) ?: normalize(fromPath(rest))
                return candidate?.let(::PairingQrPayload)
            }
            return normalize(text)?.let(::PairingQrPayload)
        }

        fun normalize(raw: String?): String? {
            val compact = raw?.trim().orEmpty()
                .filterNot { it == ':' || it == '-' || it == ' ' || it == '.' }
            if (compact.length != MAC_HEX_LENGTH) return null
            if (!compact.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) return null
            if (compact.all { it == '0' }) return null
            if (compact.uppercase() == BROADCAST_MAC) return null
            return compact.uppercase().chunked(2).joinToString(":")
        }

        private fun fromQuery(rest: String): String? {
            val query = rest.substringAfter('?', "")
            if (query.isEmpty()) return null
            query.split('&').forEach { pair ->
                val key = pair.substringBefore('=').trim().lowercase()
                if (key in PARAM_KEYS) {
                    val value = java.net.URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
                    if (value.isNotBlank()) return value
                }
            }
            return null
        }

        private fun fromPath(rest: String): String? {
            val authorityAndPath = rest.substringBefore('?').trim('/')
            val segments = authorityAndPath.split('/', '?', '#').filter { it.isNotBlank() }
            return segments.lastOrNull()
        }

        private const val URI_SCHEME = "obot://"
        private const val BROADCAST_MAC = "FFFFFFFFFFFF"
    }
}

/** BLE 扫描候选：只收 `obot` 前缀板，按 RSSI 由强到弱。 */
internal data class BoardCandidate(
    val name: String,
    val address: String,
    val rssi: Int,
    val bonded: Boolean = false,
)

internal object BoardCandidates {
    const val NAME_PREFIX = BleControlGatt.DEVICE_NAME_PREFIX

    /** 只接受 `obot` 前缀后紧跟分隔符（`-`/空格）的板广播名；裸前缀本身不算候选。 */
    fun isCandidate(name: String?): Boolean = BleControlGatt.isPeripheralDeviceName(name)

    /** 已配对候选无实时 RSSI 的哨兵值；列表文案据此显示「已配对」而非信号强度。 */
    const val BONDED_RSSI: Int = Int.MIN_VALUE

    /** 把系统已配对设备（name/address 对）收敛为候选：只留 obot 前缀板，同 MAC 去重。 */
    fun bondedCandidates(devices: List<Pair<String?, String>>): List<BoardCandidate> = devices
        .filter { (name, address) -> isCandidate(name) && address.isNotBlank() }
        .groupBy { (_, address) -> address.trim().uppercase() }
        .values
        .mapNotNull { group ->
            val (name, address) = group.first()
            val cleanName = name?.trim().orEmpty()
            if (cleanName.isEmpty()) null else BoardCandidate(cleanName, address.trim().uppercase(), BONDED_RSSI, bonded = true)
        }
        .sortedBy { it.name }

    /**
     * 扫描候选与已配对候选合并：扫描结果在前（保持信号排序）、同 MAC 去重后标记 bonded，
     * 仅已配对的板追加在后。已配对板被系统连走停播时，扫描为空也能列出它。
     */
    fun merge(scanned: List<BoardCandidate>, bonded: List<BoardCandidate>): List<BoardCandidate> {
        val bondedByAddress = bondedCandidates(bonded.map { it.name to it.address })
            .associateBy { it.address }
        val rankedScanned = rank(scanned).map { candidate ->
            if (candidate.address in bondedByAddress) candidate.copy(bonded = true) else candidate
        }
        val scannedAddresses = rankedScanned.mapTo(mutableSetOf()) { it.address }
        return rankedScanned + bondedByAddress.values.filter { it.address !in scannedAddresses }
    }

    /** 同一 MAC 多次广播取最强 RSSI，再整体按 RSSI 降序（同强度按名称稳定排序）。 */
    fun rank(entries: List<BoardCandidate>): List<BoardCandidate> = entries
        .filter { isCandidate(it.name) && it.address.isNotBlank() }
        .groupBy { it.address.trim().uppercase() }
        .values
        .mapNotNull { group -> group.maxByOrNull { it.rssi } }
        .map { it.copy(name = it.name.trim(), address = it.address.trim().uppercase()) }
        .sortedWith(compareByDescending<BoardCandidate> { it.rssi }.thenBy { it.name })
}

/** 系统蓝牙配对 seam：生产实现走 `BluetoothDevice.createBond()`，单测用替身。 */
internal interface BluetoothBonder {
    fun createBond(address: String): Boolean
    fun isBonded(address: String): Boolean
}

internal class AndroidBluetoothBonder(
    private val adapterProvider: () -> BluetoothAdapter? = {
        @Suppress("DEPRECATION")
        BluetoothAdapter.getDefaultAdapter()
    },
) : BluetoothBonder {
    @SuppressLint("MissingPermission")
    override fun createBond(address: String): Boolean = runCatching {
        val adapter = adapterProvider() ?: return false
        val device: BluetoothDevice = adapter.getRemoteDevice(address)
        device.createBond()
    }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    override fun isBonded(address: String): Boolean = runCatching {
        val adapter = adapterProvider() ?: return false
        adapter.getRemoteDevice(address).bondState == BluetoothDevice.BOND_BONDED
    }.getOrDefault(false)
}

internal enum class PairingStart {
    /** 载荷不是合法板 MAC。 */
    INVALID,

    /** 已拉起系统配对弹窗，等待 BOND_BONDED 后自动建连。 */
    BONDING,

    /** 已配对，直接建连控制通道。 */
    CONNECTING,
}

/**
 * 免口令扫码/选板配对流程：解析地址 → `createBond()` 拉起系统配对弹窗 →
 * 绑定完成后自动建立控制通道。口令为空是合法路径（固件只在 SMP 加密链路上接受裸 `hello`）。
 */
internal class BoardPairingController(
    private val bonder: BluetoothBonder,
    private val connect: (String) -> Unit,
) {
    fun onScanned(rawPayload: String?): PairingStart {
        val payload = PairingQrPayload.parse(rawPayload) ?: return PairingStart.INVALID
        return pair(payload.address)
    }

    fun pair(address: String): PairingStart {
        val mac = PairingQrPayload.normalize(address) ?: return PairingStart.INVALID
        if (bonder.isBonded(mac)) {
            connect(mac)
            return PairingStart.CONNECTING
        }
        if (bonder.createBond(mac)) return PairingStart.BONDING
        // createBond 返回 false 也可能是系统已存在绑定记录：再确认一次后直接建连。
        if (bonder.isBonded(mac)) {
            connect(mac)
            return PairingStart.CONNECTING
        }
        return PairingStart.INVALID
    }

    /** 系统配对回调：绑定成功即自动建连。 */
    fun onBondStateChanged(address: String, bonded: Boolean): Boolean {
        if (!bonded) return false
        val mac = PairingQrPayload.normalize(address) ?: return false
        connect(mac)
        return true
    }
}
