package com.obot.app.bridge

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@Implements(BluetoothGatt::class)
class RecordingGattShadow : ShadowBluetoothGatt() {
    companion object {
        val requestedMtus = mutableListOf<Int>()
    }

    @Implementation
    protected override fun requestMtu(mtu: Int): Boolean {
        requestedMtus += mtu
        // 模拟真实 Android 接受请求但 onMtuChanged 永不回调的协议栈卡死场景。
        return true
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], shadows = [RecordingGattShadow::class])
class BleTransportConnectFailureTest {
    @Before
    fun setUp() {
        RecordingGattShadow.requestedMtus.clear()
    }

    @After
    fun tearDown() {
        RecordingGattShadow.requestedMtus.clear()
    }

    private fun startConnect(transport: BleGattTransport, device: android.bluetooth.BluetoothDevice, timeoutMs: Long): Pair<Thread, AtomicBoolean> {
        val result = AtomicBoolean(true)
        val worker = Thread { result.set(transport.connect(device, timeoutMs = timeoutMs)) }
        worker.start()
        return worker to result
    }

    private fun awaitGatt(device: android.bluetooth.BluetoothDevice): BluetoothGatt {
        val shadowDevice = shadowOf(device)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (shadowDevice.bluetoothGatts.isEmpty() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue("connectGatt 必须创建 GATT 实例", shadowDevice.bluetoothGatts.isNotEmpty())
        return shadowDevice.bluetoothGatts.first()
    }

    @Test
    fun `connect timeout while waiting for mtu reports MTU_TIMEOUT after requestMtu 517`() {
        val app = RuntimeEnvironment.getApplication()
        val device = app.getSystemService(BluetoothManager::class.java).adapter
            .getRemoteDevice("AA:BB:CC:DD:EE:91")
        val transport = BleGattTransport(app)
        val (worker, result) = startConnect(transport, device, timeoutMs = 250)
        val gatt = awaitGatt(device)
        val callback = ReflectionHelpers.getField<BluetoothGattCallback>(transport, "callback")
        callback.onConnectionStateChange(
            gatt,
            BluetoothGatt.GATT_SUCCESS,
            BluetoothProfile.STATE_CONNECTED,
        )
        worker.join(2_000)
        assertFalse("等待 MTU 超时后 connect 必须返回 false", result.get())
        assertEquals("CONNECTED 后等待 MTU 超时必须归因 MTU_TIMEOUT", BleGattConnectFailure.MTU_TIMEOUT, transport.lastConnectFailure)
        assertEquals("CONNECTED 后必须发起 MTU=517 协商", listOf(517), RecordingGattShadow.requestedMtus)
    }

    @Test
    fun `disconnect during mtu wait preserves mtu timeout attribution`() {
        val app = RuntimeEnvironment.getApplication()
        val device = app.getSystemService(BluetoothManager::class.java).adapter
            .getRemoteDevice("AA:BB:CC:DD:EE:92")
        val transport = BleGattTransport(app)
        val (worker, result) = startConnect(transport, device, timeoutMs = 250)
        val gatt = awaitGatt(device)
        val callback = ReflectionHelpers.getField<BluetoothGattCallback>(transport, "callback")
        callback.onConnectionStateChange(
            gatt,
            BluetoothGatt.GATT_SUCCESS,
            BluetoothProfile.STATE_CONNECTED,
        )
        callback.onConnectionStateChange(
            gatt,
            BluetoothGatt.GATT_SUCCESS,
            BluetoothProfile.STATE_DISCONNECTED,
        )
        worker.join(2_000)
        assertFalse(result.get())
        assertEquals(
            "HID 已连后私有 GATT 等待 MTU 期间被系统断开仍必须归因 MTU_TIMEOUT",
            BleGattConnectFailure.MTU_TIMEOUT,
            transport.lastConnectFailure,
        )
    }

    @Test
    fun `connect timeout before connected state reports CONNECT_TIMEOUT`() {
        val app = RuntimeEnvironment.getApplication()
        val device = app.getSystemService(BluetoothManager::class.java).adapter
            .getRemoteDevice("AA:BB:CC:DD:EE:93")
        val transport = BleGattTransport(app)
        assertFalse(transport.connect(device, timeoutMs = 40))
        assertEquals(BleGattConnectFailure.CONNECT_TIMEOUT, transport.lastConnectFailure)
        assertTrue("尚未 CONNECTED 时不得发起 MTU 协商", RecordingGattShadow.requestedMtus.isEmpty())
    }
}
