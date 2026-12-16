package com.obot.app.bridge

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.IntentCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** CDC function layout of the ESP32-S3 `USBHID + USBCDC` composite device. */
internal data class CdcInterfaceLayout(
    val commInterface: UsbInterface,
    val dataInterface: UsbInterface,
    val inputEndpoint: UsbEndpoint,
    val outputEndpoint: UsbEndpoint,
)

/** Stable identity of one USB peripheral, independent of the live `UsbDevice` parcel. */
internal data class UsbPeripheralKey(
    val deviceId: Int,
    val vendorId: Int,
    val productId: Int,
)

internal fun UsbDevice.toPeripheralKey(): UsbPeripheralKey =
    UsbPeripheralKey(deviceId, vendorId, productId)

internal object UsbCdcDeviceFilter {
    /** Espressif VID, matching `res/xml/usb_device_filter.xml`. */
    const val ESPRESSIF_VENDOR_ID = 12346

    fun matchesVendor(device: UsbDevice): Boolean = device.vendorId == ESPRESSIF_VENDOR_ID

    /**
     * Android binds kernel drivers per `bInterfaceNumber`, so claiming the CDC
     * Comm/Data interfaces never detaches the HID interface's `hid-multitouch`
     * driver. We only require one COMM + one DATA interface pair with bulk
     * endpoints; the HID touchscreen interface stays untouched.
     */
    fun layout(device: UsbDevice): CdcInterfaceLayout? {
        if (!matchesVendor(device)) return null
        var comm: UsbInterface? = null
        var data: UsbInterface? = null
        for (index in 0 until device.interfaceCount) {
            val usbInterface = device.getInterface(index)
            when (usbInterface.interfaceClass) {
                UsbConstants.USB_CLASS_COMM -> if (comm == null) comm = usbInterface
                UsbConstants.USB_CLASS_CDC_DATA -> if (data == null) data = usbInterface
            }
        }
        val commInterface = comm ?: return null
        val dataInterface = data ?: return null
        val endpoints = (0 until dataInterface.endpointCount).map { dataInterface.getEndpoint(it) }
        val input = endpoints.firstOrNull {
            it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        } ?: return null
        val output = endpoints.firstOrNull {
            it.direction == UsbConstants.USB_DIR_OUT && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        } ?: return null
        return CdcInterfaceLayout(commInterface, dataInterface, input, output)
    }

    fun candidate(manager: UsbManager): UsbDevice? =
        manager.deviceList.values.firstOrNull { layout(it) != null }
}

/**
 * Bulk endpoint over a real Android USB device.
 *
 * Android has no CDC ACM API, so the two class requests the ESP32-S3 TinyUSB
 * stack needs are issued by hand: SET_LINE_CODING and SET_CONTROL_LINE_STATE
 * with DTR|RTS. TinyUSB gates `tud_cdc_n_connected()` on DTR, so without them
 * the firmware's `Serial.write()` silently drops every reply.
 */
internal class AndroidUsbSerialEndpoint(
    private val context: Context,
    private val device: UsbDevice,
    private val layout: CdcInterfaceLayout,
) : UsbSerialEndpoint {
    private var connection: UsbDeviceConnection? = null
    private var claimedComm = false
    private var claimedData = false

    override val identity: PeripheralIdentity = PeripheralIdentity(
        address = "usb:${device.deviceId}",
        name = runCatching { device.productName }.getOrNull() ?: "AI Fei USB",
    )

    override fun open(): Boolean {
        close()
        val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        if (!manager.hasPermission(device)) return false
        val opened = manager.openDevice(device) ?: return false
        connection = opened
        claimedComm = opened.claimInterface(layout.commInterface, true)
        claimedData = opened.claimInterface(layout.dataInterface, true)
        if (!claimedComm || !claimedData) {
            close()
            return false
        }
        sendLineCoding(opened)
        // DTR|RTS: required before the firmware enables its CDC TX path.
        opened.controlTransfer(
            USB_CLASS_REQUEST_TYPE_OUT,
            CDC_SET_CONTROL_LINE_STATE,
            CDC_LINE_STATE_DTR or CDC_LINE_STATE_RTS,
            layout.commInterface.id,
            null,
            0,
            CONTROL_TIMEOUT_MS,
        )
        return true
    }

    private fun sendLineCoding(opened: UsbDeviceConnection) {
        val coding = ByteArray(7)
        coding[0] = (CDC_BAUD_RATE and 0xff).toByte()
        coding[1] = ((CDC_BAUD_RATE shr 8) and 0xff).toByte()
        coding[2] = ((CDC_BAUD_RATE shr 16) and 0xff).toByte()
        coding[3] = ((CDC_BAUD_RATE shr 24) and 0xff).toByte()
        coding[4] = 0 // one stop bit
        coding[5] = 0 // no parity
        coding[6] = 8 // 8 data bits
        opened.controlTransfer(
            USB_CLASS_REQUEST_TYPE_OUT,
            CDC_SET_LINE_CODING,
            0,
            layout.commInterface.id,
            coding,
            coding.size,
            CONTROL_TIMEOUT_MS,
        )
    }

    override fun write(bytes: ByteArray): Int {
        val opened = connection ?: return -1
        return opened.bulkTransfer(layout.outputEndpoint, bytes, bytes.size, BULK_WRITE_TIMEOUT_MS)
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        val opened = connection ?: return -1
        return opened.bulkTransfer(layout.inputEndpoint, buffer, buffer.size, timeoutMs)
    }

    /** A removed device disappears from [UsbManager.deviceList] even before close(). */
    override fun isAttached(): Boolean {
        if (connection == null) return false
        val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        return manager.deviceList.values.any { it.deviceId == device.deviceId }
    }

    override fun close() {
        val opened = connection
        connection = null
        if (opened != null) {
            if (claimedData) runCatching { opened.releaseInterface(layout.dataInterface) }
            if (claimedComm) runCatching { opened.releaseInterface(layout.commInterface) }
            runCatching { opened.close() }
        }
        claimedComm = false
        claimedData = false
    }

    private companion object {
        const val USB_CLASS_REQUEST_TYPE_OUT = 0x21 // host-to-device, class, interface
        const val CDC_SET_LINE_CODING = 0x20
        const val CDC_SET_CONTROL_LINE_STATE = 0x22
        const val CDC_LINE_STATE_DTR = 0x01
        const val CDC_LINE_STATE_RTS = 0x02
        const val CDC_BAUD_RATE = 115200
        const val CONTROL_TIMEOUT_MS = 1_000
        const val BULK_WRITE_TIMEOUT_MS = 2_000
    }
}

/** Supplies an already-authorized CDC endpoint, requesting USB permission once. */
internal interface WiredEndpointSource {
    fun acquire(context: Context, requestPermission: Boolean): WiredEndpointCandidate?
}

/** Endpoint plus the device that backs it, so the host can key its wired session. */
internal data class WiredEndpointCandidate(
    val endpoint: UsbSerialEndpoint,
    val deviceKey: UsbPeripheralKey,
)

internal class AndroidWiredEndpointSource : WiredEndpointSource {
    override fun acquire(context: Context, requestPermission: Boolean): WiredEndpointCandidate? {
        val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
        val device = UsbCdcDeviceFilter.candidate(manager) ?: return null
        if (!manager.hasPermission(device)) {
            if (!requestPermission) return null
            if (!requestUsbPermission(context, manager, device)) return null
        }
        val layout = UsbCdcDeviceFilter.layout(device) ?: return null
        return WiredEndpointCandidate(
            endpoint = AndroidUsbSerialEndpoint(context, device, layout),
            deviceKey = device.toPeripheralKey(),
        )
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun requestUsbPermission(context: Context, manager: UsbManager, device: UsbDevice): Boolean {
        val latch = CountDownLatch(1)
        val granted = java.util.concurrent.atomic.AtomicBoolean(false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != ACTION_USB_PERMISSION) return
                val target = IntentCompat.getParcelableExtra(
                    intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java,
                )
                if (target != null && target.deviceId != device.deviceId) return
                granted.set(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
                latch.countDown()
            }
        }
        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        try {
            val mutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
            val pending = PendingIntent.getBroadcast(context, 0, intent, flags)
            manager.requestPermission(device, pending)
            if (!latch.await(PERMISSION_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return false
            return granted.get()
        } catch (_: Exception) {
            return false
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    private companion object {
        const val ACTION_USB_PERMISSION = "com.obot.app.USB_PERMISSION"
        const val PERMISSION_TIMEOUT_MS = 20_000L
    }
}
