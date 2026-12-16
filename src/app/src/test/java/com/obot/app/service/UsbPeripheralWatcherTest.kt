package com.obot.app.service

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Looper
import com.obot.app.bridge.UsbPeripheralKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Receiver wiring of the USB hot-switch event source.
 *
 * The broadcast receiver is registered dynamically and must forward only the
 * two USB device actions to their reconcile callbacks. A `UsbDevice` is built
 * through the Robolectric-instrumented constructor so `EXTRA_DEVICE` parsing and
 * `toPeripheralKey()` run for real instead of always taking the null branch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class UsbPeripheralWatcherTest {

    private lateinit var app: Context
    private var watcher: UsbPeripheralWatcher? = null

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
    }

    @After
    fun tearDown() {
        watcher?.stop()
        watcher = null
    }

    private fun send(action: String) {
        app.sendBroadcast(Intent(action))
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Minimal `UsbDevice` for intent parsing; Robolectric maps every name to id 0. */
    private fun testUsbDevice(vendorId: Int = 12346, productId: Int = 4001): UsbDevice {
        val device = UsbDevice::class.java.getDeclaredConstructor().newInstance()
        val constructor = UsbDevice::class.java.getDeclaredMethod(
            "__constructor__",
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            String::class.java,
            String::class.java,
            String::class.java,
            Array<UsbConfiguration>::class.java,
            Class.forName("android.hardware.usb.IUsbSerialReader"),
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        val serialReaderClass = Class.forName("android.hardware.usb.IUsbSerialReader")
        val serialReader = java.lang.reflect.Proxy.newProxyInstance(
            UsbDevice::class.java.classLoader,
            arrayOf(serialReaderClass),
        ) { _, method, _ ->
            when (method.name) {
                "getSerial" -> "SN-TEST"
                "hashCode" -> 0
                "equals" -> false
                "toString" -> "IUsbSerialReaderStub"
                else -> null
            }
        }
        constructor.isAccessible = true
        constructor.invoke(
            device, "/dev/bus/usb/001/002", vendorId, productId, 0, 0, 0,
            "Espressif", "obot USB", "1.0",
            emptyArray<UsbConfiguration>(), serialReader, false, false, false, false, false,
        )
        return device
    }

    @Test
    fun `usb attach and detach broadcasts reach their reconcile callbacks`() {
        val attached = CopyOnWriteArrayList<UsbPeripheralKey?>()
        val detached = CopyOnWriteArrayList<UsbPeripheralKey?>()
        val active = UsbPeripheralWatcher(app, { attached += it }, { detached += it })
        watcher = active
        active.start()

        send(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        send(UsbManager.ACTION_USB_DEVICE_DETACHED)

        assertEquals(1, attached.size)
        assertNull("广播缺少 EXTRA_DEVICE 时按未知设备交接", attached.single())
        assertEquals(1, detached.size)
        assertNull(detached.single())
    }

    @Test
    fun `broadcast device extra is mapped to the peripheral key`() {
        val device = testUsbDevice(vendorId = 12346, productId = 4001)
        val attached = CopyOnWriteArrayList<UsbPeripheralKey?>()
        val detached = CopyOnWriteArrayList<UsbPeripheralKey?>()
        val active = UsbPeripheralWatcher(app, { attached += it }, { detached += it })
        watcher = active
        active.start()

        app.sendBroadcast(
            Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device),
        )
        app.sendBroadcast(
            Intent(UsbManager.ACTION_USB_DEVICE_DETACHED).putExtra(UsbManager.EXTRA_DEVICE, device),
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(
            UsbPeripheralKey(deviceId = device.deviceId, vendorId = 12346, productId = 4001),
            attached.single(),
        )
        assertEquals(attached.single(), detached.single())
    }

    @Test
    fun `unrelated broadcasts are ignored and stop unregisters the receiver`() {
        val attached = CopyOnWriteArrayList<UsbPeripheralKey?>()
        val detached = CopyOnWriteArrayList<UsbPeripheralKey?>()
        val active = UsbPeripheralWatcher(app, { attached += it }, { detached += it })
        watcher = active
        active.start()

        send("android.intent.action.SOMETHING_ELSE")

        assertTrue(attached.isEmpty())
        assertTrue(detached.isEmpty())

        active.stop()
        send(UsbManager.ACTION_USB_DEVICE_ATTACHED)

        assertTrue("stop() 之后不得再收到插拔事件", attached.isEmpty())
    }
}
