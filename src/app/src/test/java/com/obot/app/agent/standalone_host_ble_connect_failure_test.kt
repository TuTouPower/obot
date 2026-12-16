package com.obot.app.agent

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import com.obot.app.bridge.BleGattConnectFailure
import com.obot.app.bridge.BleGattTransport
import com.obot.app.bridge.BleHogpPolicy
import com.obot.app.bridge.PeripheralConnectFailureTracker
import com.obot.app.service.AutoRecoveryPreferences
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
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StandaloneHostBleConnectFailureTest {
    private fun app() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        val app = app()
        StandaloneAgentHost.resetForTest()
        assertEquals(0, StandaloneAgentHost.connectFailureTracker.consecutiveMtuTimeouts)
        app.getSharedPreferences("obot_ble", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("obot_auto_recovery", Context.MODE_PRIVATE).edit().clear().commit()
        AutoRecoveryPreferences.clearForTest(app)
        shadowOf(app).grantPermissions(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
        )
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(emptySet())
        StandaloneAgentHost.hogpPolicy = BleHogpPolicy(
            hogpPriorityYieldMs = 0L,
            pollIntervalMs = 10L,
            smpSettleBeforeMtuMs = 0L,
            splitBrainSettleWaitMs = 0L,
            aclTeardownBeforeNudgeMs = 0L,
            aclReleaseWindowMs = 0L,
            maxSplitBrainRecoveries = 0,
        )
    }

    @After
    fun tearDown() {
        val app = app()
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setBondedDevices(emptySet())
        AutoRecoveryPreferences.clearForTest(app)
        StandaloneAgentHost.resetForTest()
        assertEquals(0, StandaloneAgentHost.connectFailureTracker.consecutiveMtuTimeouts)
    }

    private fun bondBoard() {
        val app = app()
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        val board = adapter.getRemoteDevice("AA:BB:CC:DD:EE:01")
        shadowOf(board).setName("obot-l6cLxTXx")
        shadowOf(board).setBondState(BluetoothDevice.BOND_BONDED)
        shadowOf(adapter).setBondedDevices(setOf(board))
    }

    private fun failWith(failure: BleGattConnectFailure?) {
        StandaloneAgentHost.peripheralGattConnectOverride = { transport, _ ->
            ReflectionHelpers.setField(transport, "lastConnectFailure", failure)
            false
        }
    }

    @Test
    fun `connect peripheral mtu diagnostics reach lastError preserve legacy copy and reset on manual disconnect`() {
        val app = app()
        bondBoard()
        StandaloneAgentHost.hidInputMountedChecker = { true }

        failWith(BleGattConnectFailure.MTU_TIMEOUT)
        val first = StandaloneAgentHost.connectPeripheral(app)
        assertFalse(first.connected)
        assertEquals(
            PeripheralConnectFailureTracker.FIRST_MTU_TIMEOUT_MESSAGE,
            first.lastError,
        )
        assertEquals(
            PeripheralConnectFailureTracker.FIRST_MTU_TIMEOUT_MESSAGE,
            StandaloneAgentHost.peripheralState.value.lastError,
        )

        val second = StandaloneAgentHost.connectPeripheral(app)
        assertEquals(
            PeripheralConnectFailureTracker.PERSISTENT_MTU_TIMEOUT_MESSAGE,
            second.lastError,
        )

        failWith(BleGattConnectFailure.CONNECT_TIMEOUT)
        val nonMtu = StandaloneAgentHost.connectPeripheral(app)
        assertEquals(
            "非 MTU 失败必须保留原有配对/上电文案",
            "请先在系统蓝牙中配对 obot 设备并确保外设上电",
            nonMtu.lastError,
        )

        failWith(BleGattConnectFailure.MTU_TIMEOUT)
        val afterNonMtuReset = StandaloneAgentHost.connectPeripheral(app)
        assertEquals(
            "非 MTU 失败后连续计数已清零，再次 MTU 超时回到首次诊断",
            PeripheralConnectFailureTracker.FIRST_MTU_TIMEOUT_MESSAGE,
            afterNonMtuReset.lastError,
        )

        StandaloneAgentHost.disconnectPeripheral(app)
        val afterManualDisconnect = StandaloneAgentHost.connectPeripheral(app)
        assertEquals(
            "手动断开必须清零连续 MTU 超时计数",
            PeripheralConnectFailureTracker.FIRST_MTU_TIMEOUT_MESSAGE,
            afterManualDisconnect.lastError,
        )

        failWith(BleGattConnectFailure.CONNECT_FAILED)
        val connectFailed = StandaloneAgentHost.connectPeripheral(app)
        assertEquals(
            "连接失败不得被改写为新增文案",
            "请先在系统蓝牙中配对 obot 设备并确保外设上电",
            connectFailed.lastError,
        )
    }

    @Test
    fun `background reconnect schedules exact mtu timeout delays without skipping first tiers`() {
        val app = app()
        bondBoard()
        AutoRecoveryPreferences.markPeripheralConnected(app)
        StandaloneAgentHost.hidInputMountedChecker = { true }
        failWith(BleGattConnectFailure.MTU_TIMEOUT)

        val delays = mutableListOf<Long>()
        val tasks = mutableListOf<() -> Unit>()
        StandaloneAgentHost.autoReconnectScheduler = { delayMs, task ->
            delays += delayMs
            tasks += task
            ({})
        }
        StandaloneAgentHost.triggerAutoReconnectIfEligible(app, "test")
        repeat(7) {
            assertTrue("缺少第 $it 个后台重连任务", tasks.isNotEmpty())
            tasks.removeAt(0).invoke()
        }
        assertEquals(
            "后台重连必须从首次 MTU 超时即按 15s/30s/60s/120s/300s/600s 逐档提升并封顶",
            listOf(0L, 15_000L, 30_000L, 60_000L, 120_000L, 300_000L, 600_000L, 600_000L),
            delays,
        )
        assertFalse(StandaloneAgentHost.peripheralState.value.connected)
        assertEquals(
            PeripheralConnectFailureTracker.PERSISTENT_MTU_TIMEOUT_MESSAGE,
            StandaloneAgentHost.peripheralState.value.lastError,
        )
    }
}
