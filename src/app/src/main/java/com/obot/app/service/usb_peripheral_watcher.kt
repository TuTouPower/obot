package com.obot.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.obot.app.bridge.UsbPeripheralKey
import com.obot.app.bridge.toPeripheralKey

/** Reconcile the host should run for a USB device broadcast. */
internal enum class UsbPeripheralSignal { ATTACHED, DETACHED }

/**
 * Intent-level mapping for the USB device broadcasts.
 *
 * Kept separate from the receiver so the action list and the `EXTRA_DEVICE`
 * read live in one place; [deviceKey] is null when the system omits the extra,
 * which the host treats as an unknown device.
 */
internal object UsbPeripheralBroadcast {
    fun signal(action: String?): UsbPeripheralSignal? = when (action) {
        UsbManager.ACTION_USB_DEVICE_ATTACHED -> UsbPeripheralSignal.ATTACHED
        UsbManager.ACTION_USB_DEVICE_DETACHED -> UsbPeripheralSignal.DETACHED
        else -> null
    }

    fun deviceKey(intent: Intent?): UsbPeripheralKey? {
        val device = intent?.let {
            IntentCompat.getParcelableExtra(it, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } ?: return null
        return device.toPeripheralKey()
    }
}

/**
 * 原生 USB 插拔监听：待命期保持注册，拔插事件只做一次交接回调。
 *
 * 动态注册覆盖 App 已在后台待命但 Activity 未创建的场景；manifest 中的
 * `USB_DEVICE_ATTACHED` 拉起只负责唤醒 UI。事件携带拔出/插入的具体设备，
 * 过滤逻辑在外设发现层完成，其他 USB 设备（鼠标、U 盘）不会触发有线接管，
 * 拔出无关设备也不会误断开当前有线会话。
 */
internal class UsbPeripheralWatcher(
    private val context: Context,
    private val onDeviceAttached: (UsbPeripheralKey?) -> Unit,
    private val onDeviceDetached: (UsbPeripheralKey?) -> Unit,
) {
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(receiverContext: Context?, intent: Intent?) {
            when (UsbPeripheralBroadcast.signal(intent?.action)) {
                UsbPeripheralSignal.ATTACHED ->
                    onDeviceAttached(UsbPeripheralBroadcast.deviceKey(intent))
                UsbPeripheralSignal.DETACHED ->
                    onDeviceDetached(UsbPeripheralBroadcast.deviceKey(intent))
                null -> Unit
            }
        }
    }

    fun start() {
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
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
