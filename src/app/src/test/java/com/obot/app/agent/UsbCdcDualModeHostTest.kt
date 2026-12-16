package com.obot.app.agent

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Looper
import com.obot.app.bridge.BleHidClient
import com.obot.app.bridge.ControlTransport
import com.obot.app.bridge.FakeUsbFirmwareEndpoint
import com.obot.app.bridge.HidMode
import com.obot.app.bridge.HidTransport
import com.obot.app.bridge.LinkState
import com.obot.app.bridge.PeripheralIdentity
import com.obot.app.bridge.UsbPeripheralKey
import com.obot.app.bridge.UsbSerialEndpoint
import com.obot.app.bridge.WiredEndpointCandidate
import com.obot.app.bridge.WiredEndpointSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Wired/BLE hot switch: an authorized USB CDC attach wins over the BLE
 * session, a detach cleans up every wired write path and restores BLE.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class UsbCdcDualModeHostTest {

    private lateinit var app: Context

    /** Minimal recording BLE transport; replies keep the handshake and status legal. */
    private class RecordingBleTransport : HidTransport {
        val writes = CopyOnWriteArrayList<String>()
        var state = LinkState.CONNECTED

        override fun write(line: String): String {
            writes.add(line)
            if (line.startsWith("hello")) return "ok hello"
            val id = line.substringBefore(' ').toIntOrNull() ?: return "err usage"
            val body = line.substringAfter(' ', "")
            return when {
                body == "status" -> "$id ok ${com.obot.app.bridge.fakeHidStatusJson(
                    mode = "ble_abs", transport = "ble_gatt", usb = "asleep", ble = "ok",
                )}"
                body == "wake_list" ->
                    """$id ok {"active":"haixiaoou","words":["haixiaoou"]}"""
                body == "ota_info" ->
                    """$id ok {"version":"0.5.0","slot":"app0","state":"valid"}"""
                else -> "$id ok"
            }
        }

        override fun state(): LinkState = state
        override fun peripheralIdentity(): PeripheralIdentity = PeripheralIdentity("AA:BB", "obot")
        override fun close() {
            state = LinkState.DISCONNECTED
        }
    }

    private class FakeEndpointSource(
        private val endpoint: UsbSerialEndpoint,
        private val key: UsbPeripheralKey = UsbPeripheralKey(deviceId = 7, vendorId = 12346, productId = 4001),
    ) : WiredEndpointSource {
        val acquireCalls = AtomicInteger()

        /** Emulates "no CDC device present" while the cold-start reconcile runs. */
        @Volatile var available = true

        override fun acquire(context: Context, requestPermission: Boolean): WiredEndpointCandidate? {
            acquireCalls.incrementAndGet()
            if (!available) return null
            return WiredEndpointCandidate(endpoint, key)
        }
    }

    private fun readySnapshot() = PeripheralStatusSnapshot(
        connected = true,
        hidReady = true,
        bleHidReady = true,
        mode = HidMode.BLE_ABS,
        transport = ControlTransport.BLE_GATT,
    )

    private val wiredKey = UsbPeripheralKey(deviceId = 7, vendorId = 12346, productId = 4001)
    private val otherKey = UsbPeripheralKey(deviceId = 8, vendorId = 0x1d6b, productId = 2)

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        StandaloneAgentHost.resetForTest()
    }

    @After
    fun tearDown() {
        StandaloneAgentHost.resetForTest()
    }

    private fun sendUsbBroadcast(action: String) {
        app.sendBroadcast(Intent(action))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun sendUsbBroadcast(action: String, device: UsbDevice) {
        app.sendBroadcast(Intent(action).putExtra(UsbManager.EXTRA_DEVICE, device))
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Real `UsbDevice` for `EXTRA_DEVICE`; Robolectric maps every name to deviceId 0. */
    private fun testUsbDevice(vendorId: Int = 12346, productId: Int = 4001): UsbDevice {
        val device = UsbDevice::class.java.getDeclaredConstructor().newInstance()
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
            serialReaderClass,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        constructor.isAccessible = true
        constructor.invoke(
            device, "/dev/bus/usb/001/002", vendorId, productId, 0, 0, 0,
            "Espressif", "obot USB", "1.0",
            emptyArray<UsbConfiguration>(), serialReader, false, false, false, false, false,
        )
        return device
    }

    private fun waitUntil(deadlineMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(20)
        }
        return false
    }

    private fun waitUntilWired(deadlineMs: Long = 5_000): Boolean = waitUntil(deadlineMs) {
        StandaloneAgentHost.activeControlTransport() == ControlTransport.USB_CDC &&
            StandaloneAgentHost.activePointer() != null
    }

    @Test
    fun `wired takeover is driven by the attach broadcast not the cold start reconcile`() {
        val ble = RecordingBleTransport()
        val bleClient = BleHidClient(ble).apply { connect() }
        StandaloneAgentHost.installTestPeripheral(bleClient, snapshot = readySnapshot())
        val bleWritesBefore = ble.writes.size
        val usb = FakeUsbFirmwareEndpoint()
        val source = FakeEndpointSource(usb).apply { available = false }
        StandaloneAgentHost.installTestWiredEndpointSource(source)
        StandaloneAgentHost.ensureUsbWatcher(app)

        // Drain the cold-start reconcile first: it runs with no device present,
        // so anything later is caused by the broadcast itself.
        assertTrue("冷启动对账必须先跑完", waitUntil { source.acquireCalls.get() >= 1 })
        assertEquals(ControlTransport.NONE, StandaloneAgentHost.activeControlTransport())

        source.available = true
        source.acquireCalls.set(0)
        val device = testUsbDevice()
        sendUsbBroadcast(UsbManager.ACTION_USB_DEVICE_ATTACHED, device)

        assertTrue("ATTACHED 广播必须自己触达有线对账", waitUntilWired())
        assertEquals("只有广播路径才允许再取一次端点", 1, source.acquireCalls.get())
        assertEquals("hello", usb.writes.first())

        // Pointer traffic now goes to the wired endpoint only.
        StandaloneAgentHost.activePointer()!!.tap(500, 500)
        assertTrue(usb.writes.any { it.endsWith("in_mode usb_abs tap 16384 16384") })
        assertEquals("有线接管后不得再向蓝牙写入", bleWritesBefore, ble.writes.size)
    }

    @Test
    fun `matching detach broadcast tears the wired session down and restores bluetooth`() {
        val usb = FakeUsbFirmwareEndpoint()
        val device = testUsbDevice()
        StandaloneAgentHost.installTestWiredEndpointSource(FakeEndpointSource(usb).apply { available = false })
        StandaloneAgentHost.attachWiredControl(
            app,
            usb,
            UsbPeripheralKey(deviceId = device.deviceId, vendorId = 12346, productId = 4001),
        )
        val restoreCalls = AtomicInteger()
        StandaloneAgentHost.bleRestoreOverride = { _ ->
            restoreCalls.incrementAndGet()
        }
        StandaloneAgentHost.ensureUsbWatcher(app)

        sendUsbBroadcast(UsbManager.ACTION_USB_DEVICE_DETACHED, device)

        assertTrue("DETACHED 广播必须关闭有线端点", waitUntil { usb.closed })
        assertEquals(1, restoreCalls.get())
        assertEquals(ControlTransport.NONE, StandaloneAgentHost.activeControlTransport())
        assertNull(StandaloneAgentHost.activeClient())
    }

    @Test
    fun `detach broadcast for another device keeps the wired session`() {
        val usb = FakeUsbFirmwareEndpoint()
        val device = testUsbDevice() // deviceId 0 in Robolectric
        StandaloneAgentHost.installTestWiredEndpointSource(FakeEndpointSource(usb).apply { available = false })
        StandaloneAgentHost.attachWiredControl(app, usb, wiredKey) // deviceId 7
        val restoreCalls = AtomicInteger()
        StandaloneAgentHost.bleRestoreOverride = { _ -> restoreCalls.incrementAndGet() }
        StandaloneAgentHost.ensureUsbWatcher(app)

        sendUsbBroadcast(UsbManager.ACTION_USB_DEVICE_DETACHED, device)

        Thread.sleep(300)
        assertEquals(ControlTransport.USB_CDC, StandaloneAgentHost.activeControlTransport())
        assertFalse(usb.closed)
        assertEquals(0, restoreCalls.get())
    }

    @Test
    fun `broadcast with an unrelated action leaves the wired session untouched`() {
        val usb = FakeUsbFirmwareEndpoint()
        StandaloneAgentHost.installTestWiredEndpointSource(FakeEndpointSource(usb).apply { available = false })
        StandaloneAgentHost.attachWiredControl(app, usb, wiredKey)
        val restoreCalls = AtomicInteger()
        StandaloneAgentHost.bleRestoreOverride = { _ -> restoreCalls.incrementAndGet() }
        StandaloneAgentHost.ensureUsbWatcher(app)

        app.sendBroadcast(
            Intent("android.intent.action.SOMETHING_ELSE")
                .putExtra(UsbManager.EXTRA_DEVICE, testUsbDevice()),
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(usb.closed)
        assertEquals(ControlTransport.USB_CDC, StandaloneAgentHost.activeControlTransport())
        assertEquals(0, restoreCalls.get())
    }

    @Test
    fun `watcher start reconciles a device that was already attached`() {
        val usb = FakeUsbFirmwareEndpoint()
        StandaloneAgentHost.installTestWiredEndpointSource(FakeEndpointSource(usb))

        // No ATTACHED broadcast: the cable was already plugged when the process
        // or the accessibility service started.
        StandaloneAgentHost.ensureUsbWatcher(app)

        assertTrue("冷启动对账必须接管已插入的 CDC 外设", waitUntilWired())
        assertEquals("hello", usb.writes.first())
    }

    @Test
    fun `attach for a non espressif device never asks for the usb endpoint`() {
        val usb = FakeUsbFirmwareEndpoint()
        val source = FakeEndpointSource(usb)
        StandaloneAgentHost.installTestWiredEndpointSource(source)

        StandaloneAgentHost.handleUsbAttached(app, otherKey)

        assertEquals(0, source.acquireCalls.get())
        assertEquals(ControlTransport.NONE, StandaloneAgentHost.activeControlTransport())
    }

    @Test
    fun `usb detach broadcast without the backing device keeps the wired session`() {
        val usb = FakeUsbFirmwareEndpoint()
        StandaloneAgentHost.attachWiredControl(app, usb, wiredKey)
        val writesBefore = usb.writes.size

        // A real DETACHED always carries EXTRA_DEVICE; a missing one is unknown.
        sendUsbBroadcast(UsbManager.ACTION_USB_DEVICE_DETACHED)

        assertEquals(ControlTransport.USB_CDC, StandaloneAgentHost.activeControlTransport())
        assertFalse(usb.closed)
        assertEquals(writesBefore, usb.writes.size)
    }

    @Test
    fun `detaching another usb device keeps the wired session`() {
        val usb = FakeUsbFirmwareEndpoint()
        StandaloneAgentHost.attachWiredControl(app, usb, wiredKey)

        val snapshot = StandaloneAgentHost.handleUsbDetached(app, otherKey)

        assertTrue(snapshot.connected)
        assertEquals(ControlTransport.USB_CDC, snapshot.transport)
        assertEquals(ControlTransport.USB_CDC, StandaloneAgentHost.activeControlTransport())
        assertFalse(usb.closed)
    }

    @Test
    fun `matching usb detach falls back with guidance when no bluetooth bond exists`() {
        val usb = FakeUsbFirmwareEndpoint()
        StandaloneAgentHost.attachWiredControl(app, usb, wiredKey)
        StandaloneAgentHost.bondedPeripheralChecker = { false }

        val snapshot = StandaloneAgentHost.handleUsbDetached(app, wiredKey)

        assertTrue(usb.closed)
        assertEquals(ControlTransport.NONE, snapshot.transport)
        assertEquals("USB 已断开，未发现已绑定的蓝牙外设", snapshot.lastError)
        assertNull(StandaloneAgentHost.activeClient())
        assertNull(StandaloneAgentHost.activePointer())
    }

    @Test
    fun `matching usb detach attempts to reconnect the bonded bluetooth peripheral`() {
        val usb = FakeUsbFirmwareEndpoint()
        StandaloneAgentHost.attachWiredControl(app, usb, wiredKey)
        StandaloneAgentHost.bondedPeripheralChecker = { true }
        StandaloneAgentHost.hidInputMountedChecker = { true }

        val snapshot = StandaloneAgentHost.handleUsbDetached(app, wiredKey)

        assertTrue(usb.closed)
        // The bonded branch reaches connectPeripheral; with no bluetooth device in
        // the test environment it fails on discovery instead of skipping the branch.
        assertEquals(
            "请先在系统蓝牙中配对 obot 设备并确保外设上电",
            snapshot.lastError,
        )
        assertFalse(snapshot.connected)
        assertEquals(ControlTransport.NONE, StandaloneAgentHost.activeControlTransport())
    }

    @Test
    fun `usb detach calls the bluetooth restore hook once`() {
        val usb = FakeUsbFirmwareEndpoint()
        StandaloneAgentHost.attachWiredControl(app, usb)
        val client = StandaloneAgentHost.activeClient()!!
        client.send("press")
        val writesBeforeDetach = usb.writes.size

        val restoreCalls = AtomicInteger()
        StandaloneAgentHost.bleRestoreOverride = { _ ->
            restoreCalls.incrementAndGet()
        }

        val snapshot = StandaloneAgentHost.detachWiredControl(app)

        assertEquals(1, restoreCalls.get())
        assertTrue(usb.closed)
        assertFalse(snapshot.connected)
        assertEquals(ControlTransport.NONE, snapshot.transport)
        assertNull(StandaloneAgentHost.activePointer())
        assertNull(StandaloneAgentHost.activeClient())
        assertEquals("拔线后不得继续向已断开的有线端点写入", writesBeforeDetach, usb.writes.size)
    }

    @Test
    fun `ble connect requests are ignored while wired control is active`() {
        val usb = FakeUsbFirmwareEndpoint()
        val wired = StandaloneAgentHost.attachWiredControl(app, usb)
        val writesBefore = usb.writes.size

        val current = StandaloneAgentHost.connectPeripheral(app)

        assertEquals(wired, current)
        assertEquals(writesBefore, usb.writes.size)
        assertEquals(ControlTransport.USB_CDC, StandaloneAgentHost.activeControlTransport())
    }

    @Test
    fun `failed wired handshake invokes the bluetooth restore hook once`() {
        val ble = RecordingBleTransport()
        val bleClient = BleHidClient(ble).apply { connect() }
        StandaloneAgentHost.installTestPeripheral(bleClient, snapshot = readySnapshot())
        val restoreCalls = AtomicInteger()
        StandaloneAgentHost.bleRestoreOverride = { _ -> restoreCalls.incrementAndGet() }
        val rejecting = FakeUsbFirmwareEndpoint(openSucceeds = false)

        val snapshot = StandaloneAgentHost.attachWiredControl(app, rejecting)

        assertFalse(snapshot.connected)
        assertEquals(1, restoreCalls.get())
        assertEquals(ControlTransport.NONE, StandaloneAgentHost.activeControlTransport())
        assertNull(StandaloneAgentHost.activeClient())
    }

    @Test
    fun `dead wired session is re-established without replug`() {
        val usb = FakeUsbFirmwareEndpoint()
        StandaloneAgentHost.installTestWiredEndpointSource(FakeEndpointSource(usb))
        StandaloneAgentHost.ensureUsbWatcher(app)
        assertTrue(waitUntilWired())

        val first = StandaloneAgentHost.activeClient()!!
        assertEquals(ControlTransport.USB_CDC, StandaloneAgentHost.activeControlTransport())

        // Session-level death (tagged `err auth` that cannot re-authenticate
        // mid-gesture): the transport stays open, so only a client-health
        // reaction can recover the link.
        first.onDisconnected()
        assertFalse(first.connected)

        assertTrue(
            "有线会话失活后必须自动重建，而不是等到拔插",
            waitUntil { StandaloneAgentHost.activeClient() !== first },
        )
        assertTrue(waitUntilWired())
        assertTrue(usb.writes.count { it.startsWith("hello") } >= 2)
        assertEquals(ControlTransport.USB_CDC, StandaloneAgentHost.activeControlTransport())
    }
}
