package com.obot.app.service

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.obot.app.bridge.BleControlGatt
import com.obot.app.bridge.BleDeviceDiscovery

internal sealed interface BluetoothPeripheralSignal {
    data object AdapterOn : BluetoothPeripheralSignal
    data class BondedPeripheralAclConnected(val address: String) : BluetoothPeripheralSignal
}

/**
 * 系统蓝牙状态与外设 ACL 连接广播解析器：
 * - 仅在 `ACTION_STATE_CHANGED` 进入 `STATE_ON` 时发射 `AdapterOn`；
 * - 仅在具备 `BLUETOOTH_CONNECT` 权限且设备为已配对的 `obot-*` 外设时发射
 *   `BondedPeripheralAclConnected`，过滤无关蓝牙外设及未绑定设备。
 */
internal object BluetoothPeripheralBroadcast {
    fun signal(
        context: Context,
        intent: Intent?,
        bondedAddressesProvider: () -> Set<String> = { defaultBondedAddresses(context) },
        hasConnectPermission: () -> Boolean = { hasBluetoothConnectPermission(context) },
    ): BluetoothPeripheralSignal? {
        val action = intent?.action ?: return null
        return when (action) {
            BluetoothAdapter.ACTION_STATE_CHANGED -> {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                if (state == BluetoothAdapter.STATE_ON) BluetoothPeripheralSignal.AdapterOn else null
            }
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                if (!hasConnectPermission()) return null
                val device = IntentCompat.getParcelableExtra(
                    intent,
                    BluetoothDevice.EXTRA_DEVICE,
                    BluetoothDevice::class.java,
                ) ?: return null
                if (!isBondedPeripheralDevice(device, bondedAddressesProvider)) return null
                val address = runCatching { device.address }.getOrNull().orEmpty()
                BluetoothPeripheralSignal.BondedPeripheralAclConnected(address)
            }
            else -> null
        }
    }

    internal fun hasBluetoothConnectPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    internal fun defaultBondedAddresses(context: Context): Set<String> = runCatching {
        BleDeviceDiscovery(context).bondedCandidates().mapNotNullTo(mutableSetOf()) { device ->
            device.address?.trim()?.uppercase()?.takeIf(String::isNotEmpty)
        }
    }.getOrDefault(emptySet())

    @SuppressLint("MissingPermission")
    private fun isBondedPeripheralDevice(
        device: BluetoothDevice,
        bondedAddressesProvider: () -> Set<String>,
    ): Boolean = runCatching {
        val address = device.address?.trim()?.uppercase().orEmpty()
        if (address.isNotEmpty() && address in bondedAddressesProvider()) {
            return@runCatching true
        }
        device.bondState == BluetoothDevice.BOND_BONDED &&
            BleControlGatt.isPeripheralDeviceName(device.name)
    }.getOrDefault(false)
}

/**
 * 动态监听系统蓝牙开关恢复（`STATE_ON`）与已绑定外设底层 ACL 建链（`ACTION_ACL_CONNECTED`），
 * 零轮询唤醒宿主执行合格外设后台重连；常驻无障碍服务与前后台主界面共享同一幂等生命周期。
 */
internal class BluetoothPeripheralWatcher(
    private val context: Context,
    private val onAdapterOn: () -> Unit,
    private val onBondedPeripheralAclConnected: (String) -> Unit,
    private val bondedAddressesProvider: (() -> Set<String>)? = null,
    private val hasConnectPermission: (() -> Boolean)? = null,
) {
    @Volatile
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(receiverContext: Context?, intent: Intent?) {
            val targetContext = receiverContext ?: context
            val signal = BluetoothPeripheralBroadcast.signal(
                context = targetContext,
                intent = intent,
                bondedAddressesProvider = bondedAddressesProvider
                    ?: { BluetoothPeripheralBroadcast.defaultBondedAddresses(targetContext) },
                hasConnectPermission = hasConnectPermission ?: {
                    BluetoothPeripheralBroadcast.hasBluetoothConnectPermission(targetContext)
                },
            )
            when (signal) {
                BluetoothPeripheralSignal.AdapterOn -> onAdapterOn()
                is BluetoothPeripheralSignal.BondedPeripheralAclConnected ->
                    onBondedPeripheralAclConnected(signal.address)
                null -> Unit
            }
        }
    }

    fun start() {
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        registered = true
    }

    fun stop() {
        if (!registered) return
        runCatching { context.unregisterReceiver(receiver) }
        registered = false
    }
}
