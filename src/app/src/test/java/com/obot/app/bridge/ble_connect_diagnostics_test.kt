package com.obot.app.bridge

import com.obot.app.agent.BleAutoReconnectBackoff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BleConnectDiagnosticsTest {
    @Test
    fun `connect timeout phases classify to distinct failure reasons`() {
        assertEquals(BleGattConnectFailure.CONNECT_TIMEOUT, classifyGattConnectTimeout(BleGattConnectPhase.WAITING_CONNECT))
        assertEquals(BleGattConnectFailure.MTU_TIMEOUT, classifyGattConnectTimeout(BleGattConnectPhase.WAITING_MTU))
        assertEquals(BleGattConnectFailure.SERVICE_DISCOVERY_TIMEOUT, classifyGattConnectTimeout(BleGattConnectPhase.WAITING_SERVICES))
        assertEquals(BleGattConnectFailure.GATT_SETUP_TIMEOUT, classifyGattConnectTimeout(BleGattConnectPhase.WAITING_DESCRIPTOR))
        assertEquals(BleGattConnectFailure.CONNECT_FAILED, classifyGattConnectTimeout(BleGattConnectPhase.IDLE))
        assertEquals(BleGattConnectFailure.CONNECT_FAILED, classifyGattConnectTimeout(BleGattConnectPhase.READY))
    }

    @Test
    fun `hid mounted mtu timeouts escalate misleading pairing message to power cycle guidance`() {
        var mounted = true
        val tracker = PeripheralConnectFailureTracker(hidInputMounted = { mounted })

        val first = tracker.onConnectFailure(BleGattConnectFailure.MTU_TIMEOUT)
        assertEquals("外设蓝牙控制通道响应超时，正在重试；若持续失败请断电重启外设", first)
        assertEquals(1, tracker.consecutiveMtuTimeouts)
        assertFalse(tracker.isPersistentMtuTimeout)
        assertTrue(tracker.usesMtuTimeoutBackoff)

        val second = tracker.onConnectFailure(BleGattConnectFailure.MTU_TIMEOUT)
        assertEquals("外设蓝牙异常，请断电重启外设", second)
        assertEquals(2, tracker.consecutiveMtuTimeouts)
        assertTrue(tracker.isPersistentMtuTimeout)

        // 非 MTU 失败与 HID 未挂载均必须清零，不把其它失败误报成协议栈卡死。
        assertNull(tracker.onConnectFailure(BleGattConnectFailure.CONNECT_TIMEOUT))
        assertEquals(0, tracker.consecutiveMtuTimeouts)
        assertFalse(tracker.usesMtuTimeoutBackoff)
        mounted = false
        assertNull(tracker.onConnectFailure(BleGattConnectFailure.MTU_TIMEOUT))
        assertEquals(0, tracker.consecutiveMtuTimeouts)
        mounted = true
        tracker.onConnectFailure(BleGattConnectFailure.MTU_TIMEOUT)
        assertEquals(1, tracker.consecutiveMtuTimeouts)
        tracker.onConnectSuccess()
        assertEquals(0, tracker.consecutiveMtuTimeouts)
        tracker.onConnectFailure(BleGattConnectFailure.MTU_TIMEOUT)
        tracker.onManualDisconnect()
        assertEquals(0, tracker.consecutiveMtuTimeouts)
        tracker.onConnectFailure(BleGattConnectFailure.MTU_TIMEOUT)
        assertNull(tracker.onConnectFailure(null))
        assertEquals(0, tracker.consecutiveMtuTimeouts)
    }

    @Test
    fun `connect error messages keep legacy copy for non mtu failures`() {
        assertEquals(
            "请先在系统蓝牙中配对 obot 设备并确保外设上电",
            peripheralConnectErrorMessage(targetAddress = null, diagnosed = null),
        )
        assertEquals(
            "未找到已配对的目标板 AA:BB:CC:DD:EE:FF，请重新扫码或先完成系统蓝牙配对",
            peripheralConnectErrorMessage(
                targetAddress = "AA:BB:CC:DD:EE:FF",
                diagnosed = null,
            ),
        )
        assertEquals(
            "外设蓝牙异常，请断电重启外设",
            peripheralConnectErrorMessage(
                targetAddress = null,
                diagnosed = PeripheralConnectFailureTracker.PERSISTENT_MTU_TIMEOUT_MESSAGE,
            ),
        )
    }

    @Test
    fun `backoff tables match exact ordinary and mounted mtu timeout sequences`() {
        assertEquals(
            listOf(2_000L, 4_000L, 8_000L, 15_000L, 30_000L, 60_000L, 60_000L),
            (0..6).map { BleAutoReconnectBackoff.delayForAttempt(it) },
        )
        assertEquals(
            listOf(15_000L, 30_000L, 60_000L, 120_000L, 300_000L, 600_000L, 600_000L, 600_000L),
            (1..8).map { BleAutoReconnectBackoff.delayForAttempt(attempt = 0, mountedMtuTimeouts = it) },
        )
        assertEquals(5_000L, BleControlGatt.HEARTBEAT_INTERVAL_MS)
        assertTrue("心跳间隔必须小于固件 10 秒会话超时", BleControlGatt.HEARTBEAT_INTERVAL_MS < 10_000L)
    }

    @Test
    fun `heartbeat periodically sends ping and stops after stop`() {
        val sent = AtomicInteger(0)
        val twoSent = CountDownLatch(2)
        val heartbeat = BleControlHeartbeat(
            intervalMs = 10L,
            isActive = { true },
            sendPing = {
                sent.incrementAndGet()
                twoSent.countDown()
            },
            infoLogger = {},
            warnLogger = {},
        )
        heartbeat.start()
        assertTrue("心跳必须在间隔后发送至少两次 ping", twoSent.await(1, TimeUnit.SECONDS))
        heartbeat.stop()
        val stoppedAt = sent.get()
        Thread.sleep(60)
        assertEquals("stop 后不得继续发送 ping", stoppedAt, sent.get())
    }

    @Test
    fun `heartbeat logs inaccessible session exit and rate limited ping failures`() {
        val inactiveLog = CountDownLatch(1)
        val inactiveLogs = CopyOnWriteArrayList<String>()
        val inactiveHeartbeat = BleControlHeartbeat(
            intervalMs = 5L,
            isActive = { false },
            sendPing = {},
            infoLogger = {
                inactiveLogs += it
                inactiveLog.countDown()
            },
            warnLogger = {},
        )
        inactiveHeartbeat.start()
        assertTrue("未激活退出必须记录终止原因", inactiveLog.await(1, TimeUnit.SECONDS))
        assertTrue(inactiveLogs.single().contains("session inactive"))
        inactiveHeartbeat.stop()

        val warningLog = CountDownLatch(1)
        val warnings = CopyOnWriteArrayList<String>()
        val failingHeartbeat = BleControlHeartbeat(
            intervalMs = 5L,
            isActive = { true },
            sendPing = { throw IllegalStateException("gatt busy") },
            infoLogger = {},
            warnLogger = {
                warnings += it
                warningLog.countDown()
            },
        )
        failingHeartbeat.start()
        assertTrue("心跳发送失败必须记录告警", warningLog.await(1, TimeUnit.SECONDS))
        assertTrue(warnings.first().contains("count=1"))
        assertTrue(warnings.first().contains("gatt busy"))
        failingHeartbeat.stop()
    }
}
