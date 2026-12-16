package com.obot.app.bridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.view.InputDevice
import com.obot.app.agent.PeripheralStatusSnapshot

internal data class BleHogpPolicy(
    // 魅族 20 实测纯 HOGP 建链耗时约 1.87s（d0008）；默认 3s 退让且每 100ms 轮询提前返回，已挂载即 0ms 开销。
    val hogpPriorityYieldMs: Long = 3_000L,
    val pollIntervalMs: Long = 100L,
    val smpSettleBeforeMtuMs: Long = 350L,
    val splitBrainSettleWaitMs: Long = 1_600L,
    // Android GATT 断开后 L2CAP 空闲定时器约 1s 才真正拆 ACL；先等 ACL 拆净再 nudge HidHost，避免撞死 BTA_HH_W4_CONN_ST。
    val aclTeardownBeforeNudgeMs: Long = 1_200L,
    val aclReleaseWindowMs: Long = 4_500L,
    val maxSplitBrainRecoveries: Int = 2,
) {
    companion object {
        val DEFAULT = BleHogpPolicy()
    }
}

/**
 * 协调 Android 系统蓝牙输入服务（HidHostService / HOGP 0x1812）与 App 私有 GATT 会话的时序：
 * 1) 建连前若系统尚未挂载外接输入设备，优先让出 HOGP 窗口，避免并发抢占链路加密与广播；
 * 2) 若出现「控制已连但 HID 未就绪」脑裂，有界释放 GATT 等旧 ACL 拆净后通知系统建连，再自动回连；
 * 3) 若期间用户手动断开或解绑（`shouldContinue` 变 false），立即中止在途等待与重连，不幽灵回连。
 */
internal class BleHogpCoordinator(
    private val policy: BleHogpPolicy = BleHogpPolicy.DEFAULT,
    private val isHidInputMounted: () -> Boolean,
    private val nudgeHidHost: () -> Unit = {},
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val shouldContinue: () -> Boolean = { true },
) {
    fun yieldForSystemHogpBeforeGatt() {
        if (policy.hogpPriorityYieldMs <= 0L || isHidInputMounted() || !shouldContinue()) return
        nudgeHidHost()
        waitUntilOrTimeout(policy.hogpPriorityYieldMs) { isHidInputMounted() || !shouldContinue() }
    }

    fun smpSettleDelayMs(): Long =
        if (isHidInputMounted()) 0L else policy.smpSettleBeforeMtuMs.coerceAtLeast(0L)

    fun recoverSplitBrainIfNeeded(
        initial: PeripheralStatusSnapshot,
        pollCurrentSnapshot: () -> PeripheralStatusSnapshot,
        releaseGattSession: () -> Unit,
        reconnectGattSession: () -> PeripheralStatusSnapshot,
    ): PeripheralStatusSnapshot {
        if (isSettledOrDisconnected(initial) || !shouldContinue()) return initial
        var current = waitForSplitBrainSettle(initial, pollCurrentSnapshot)
        if (isSettledOrDisconnected(current) || !shouldContinue()) return current
        repeat(policy.maxSplitBrainRecoveries.coerceAtLeast(0)) {
            if (!shouldContinue()) return current
            current = runSplitBrainRecoveryPass(current, releaseGattSession, reconnectGattSession)
            if (isSettledOrDisconnected(current) || !shouldContinue()) return current
        }
        return current.copy(
            lastError = current.lastError ?: "系统蓝牙输入通道未就绪，请在蓝牙设置中确认已开启「输入设备」",
        )
    }

    private fun isSettledOrDisconnected(snapshot: PeripheralStatusSnapshot): Boolean =
        !snapshot.connected || snapshot.hidReady || snapshot.mode == HidMode.USB_ABS

    private fun waitForSplitBrainSettle(
        initial: PeripheralStatusSnapshot,
        pollCurrentSnapshot: () -> PeripheralStatusSnapshot,
    ): PeripheralStatusSnapshot {
        var current = initial
        val settleMs = policy.splitBrainSettleWaitMs
        if (settleMs <= 0L) return current
        val step = policy.pollIntervalMs.coerceAtLeast(10L)
        var waited = 0L
        while (waited < settleMs && shouldContinue()) {
            val slice = minOf(step, settleMs - waited)
            sleeper(slice)
            waited += slice
            if (!shouldContinue()) return current
            current = pollCurrentSnapshot()
            if (isSettledOrDisconnected(current)) return current
        }
        return current
    }

    private fun runSplitBrainRecoveryPass(
        current: PeripheralStatusSnapshot,
        releaseGattSession: () -> Unit,
        reconnectGattSession: () -> PeripheralStatusSnapshot,
    ): PeripheralStatusSnapshot {
        releaseGattSession()
        val teardownWait = minOf(
            policy.aclTeardownBeforeNudgeMs.coerceAtLeast(0L),
            policy.aclReleaseWindowMs.coerceAtLeast(0L),
        )
        waitUntilOrTimeout(teardownWait) { isHidInputMounted() || !shouldContinue() }
        if (!shouldContinue()) return current
        if (!isHidInputMounted()) {
            nudgeHidHost()
            waitUntilOrTimeout(policy.aclReleaseWindowMs) { isHidInputMounted() || !shouldContinue() }
            if (!shouldContinue()) return current
        }
        return reconnectGattSession()
    }

    private inline fun waitUntilOrTimeout(totalMs: Long, condition: () -> Boolean) {
        if (totalMs <= 0L) return
        val step = policy.pollIntervalMs.coerceAtLeast(10L)
        var elapsed = 0L
        while (elapsed < totalMs && !condition()) {
            val slice = minOf(step, totalMs - elapsed)
            sleeper(slice)
            elapsed += slice
        }
    }

    companion object {
        private const val PROFILE_HID_HOST = 4

        fun isPeripheralInputDeviceMounted(
            deviceNamePrefix: String = BleControlGatt.DEVICE_NAME_PREFIX,
        ): Boolean = runCatching {
            InputDevice.getDeviceIds().any { id ->
                val dev = InputDevice.getDevice(id) ?: return@any false
                if (dev.isVirtual) return@any false
                val matchesName = dev.name?.startsWith(deviceNamePrefix, ignoreCase = true) == true
                val isPointer = (dev.sources and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
                    (dev.sources and InputDevice.SOURCE_TOUCHSCREEN) == InputDevice.SOURCE_TOUCHSCREEN
                matchesName && isPointer
            }
        }.getOrDefault(false)

        @SuppressLint("MissingPermission")
        fun bestEffortNudgeHidHost(context: Context, device: BluetoothDevice?) {
            if (device == null) return
            runCatching {
                val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
                adapter.getProfileProxy(
                    context.applicationContext,
                    object : BluetoothProfile.ServiceListener {
                        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                            try {
                                val m = proxy.javaClass.methods.firstOrNull {
                                    it.name == "connect" && it.parameterTypes.size == 1
                                }
                                m?.invoke(proxy, device)
                            } catch (_: Throwable) {
                            } finally {
                                runCatching { adapter.closeProfileProxy(profile, proxy) }
                            }
                        }

                        override fun onServiceDisconnected(profile: Int) = Unit
                    },
                    PROFILE_HID_HOST,
                )
            }
        }
    }
}
