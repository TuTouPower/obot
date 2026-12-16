package com.obot.app.service

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.os.Looper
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

/**
 * 蓝牙开关与外设 ACL 建链广播监听单测：
 * 验证动态接收器在 `STATE_ON` 与已配对 `obot-*` 外设 ACL 建链时的精确触发、
 * 无关/未绑定/缺 `BLUETOOTH_CONNECT` 权限降级隔离，以及 `start()`/`stop()` 生命周期。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class BluetoothPeripheralWatcherTest {
    private val app = RuntimeEnvironment.getApplication()
    private var watcher: BluetoothPeripheralWatcher? = null

    @Before
    fun setUp() {
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setBondedDevices(emptySet())
    }

    @After
    fun tearDown() {
        watcher?.stop()
        watcher = null
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setBondedDevices(emptySet())
    }

    private fun send(intent: Intent) {
        app.sendBroadcast(intent)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `state changed fires only on state on`() {
        var adapterOnCount = 0
        var aclCount = 0
        val active = BluetoothPeripheralWatcher(
            context = app,
            onAdapterOn = { adapterOnCount += 1 },
            onBondedPeripheralAclConnected = { aclCount += 1 },
        )
        watcher = active
        active.start()
        // 幂等重复 start 不得双倍注册。
        active.start()

        send(Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF))
        send(Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_TURNING_ON))
        send(Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_TURNING_OFF))
        send(Intent(BluetoothAdapter.ACTION_STATE_CHANGED))
        assertEquals(0, adapterOnCount)

        send(Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_ON))
        assertEquals(1, adapterOnCount)
        assertEquals(0, aclCount)

        active.stop()
        send(Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_ON))
        assertEquals("stop() 后不得继续接收 STATE_ON 广播", 1, adapterOnCount)
    }

    @Test
    fun `acl connected filters to bonded ai fei devices and ignores others and missing extras`() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter

        val bondedAiFei = adapter.getRemoteDevice("AA:BB:CC:DD:EE:01")
        shadowOf(bondedAiFei).setName("obot-l6cLxTXx")
        shadowOf(bondedAiFei).setBondState(BluetoothDevice.BOND_BONDED)

        val bondedHid = adapter.getRemoteDevice("AA:BB:CC:DD:EE:02")
        shadowOf(bondedHid).setName("obot 设备")
        shadowOf(bondedHid).setBondState(BluetoothDevice.BOND_BONDED)

        val bondedUnrelated = adapter.getRemoteDevice("AA:BB:CC:DD:EE:03")
        shadowOf(bondedUnrelated).setName("Sony WH-1000XM5")
        shadowOf(bondedUnrelated).setBondState(BluetoothDevice.BOND_BONDED)

        val bondedBarePrefix = adapter.getRemoteDevice("AA:BB:CC:DD:EE:04")
        shadowOf(bondedBarePrefix).setName("obot")
        shadowOf(bondedBarePrefix).setBondState(BluetoothDevice.BOND_BONDED)

        val unbondedAiFei = adapter.getRemoteDevice("AA:BB:CC:DD:EE:05")
        shadowOf(unbondedAiFei).setName("obot-00999999")

        shadowOf(adapter).setBondedDevices(setOf(bondedAiFei, bondedHid, bondedUnrelated, bondedBarePrefix))

        val matchedAddresses = mutableListOf<String>()
        val active = BluetoothPeripheralWatcher(
            context = app,
            onAdapterOn = {},
            onBondedPeripheralAclConnected = { matchedAddresses += it },
        )
        watcher = active
        active.start()

        send(Intent(BluetoothDevice.ACTION_ACL_CONNECTED))
        send(Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, bondedUnrelated))
        send(Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, bondedBarePrefix))
        send(Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, unbondedAiFei))
        assertTrue("无关设备、裸前缀、未绑定设备及缺 EXTRA 均须忽略: $matchedAddresses", matchedAddresses.isEmpty())

        send(Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, bondedAiFei))
        send(Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, bondedHid))
        assertEquals(listOf("AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:02"), matchedAddresses)

        // 若广播中的 BluetoothDevice parcel 暂缺 name，仍可凭已绑定 MAC 集合兜底识别。
        val unnamedSignal = BluetoothPeripheralBroadcast.signal(
            context = app,
            intent = Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(
                BluetoothDevice.EXTRA_DEVICE,
                adapter.getRemoteDevice("AA:BB:CC:DD:EE:09"),
            ),
            bondedAddressesProvider = { setOf("AA:BB:CC:DD:EE:09") },
        )
        assertEquals(BluetoothPeripheralSignal.BondedPeripheralAclConnected("AA:BB:CC:DD:EE:09"), unnamedSignal)
    }

    @Test
    fun `missing bluetooth connect permission degrades safely without calling bonded query or throwing`() {
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        assertFalse(BluetoothPeripheralBroadcast.hasBluetoothConnectPermission(app))

        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        val device = adapter.getRemoteDevice("AA:BB:CC:DD:EE:01")
        shadowOf(device).setName("obot-l6cLxTXx")
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)

        var bondedQueryCalled = false
        var aclEvents = 0
        val active = BluetoothPeripheralWatcher(
            context = app,
            onAdapterOn = {},
            onBondedPeripheralAclConnected = { aclEvents += 1 },
            bondedAddressesProvider = {
                bondedQueryCalled = true
                error("缺 BLUETOOTH_CONNECT 权限不得查询 bondedDevices")
            },
        )
        watcher = active
        active.start()

        send(Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, device))
        assertFalse(bondedQueryCalled)
        assertEquals(0, aclEvents)
    }
}
