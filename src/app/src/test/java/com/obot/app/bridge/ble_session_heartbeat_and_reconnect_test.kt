package com.obot.app.bridge

import android.bluetooth.BluetoothManager
import com.obot.app.agent.sessionReconnectDelayForAttempt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BleSessionHeartbeatAndReconnectTest {
    private class RecordingHidTransport : HidTransport {
        var linkState = LinkState.CONNECTED
        val commands = CopyOnWriteArrayList<String>()

        override fun write(line: String): String {
            if (line.startsWith("hello")) {
                commands += "hello"
                return "ok hello"
            }
            val id = line.substringBefore(' ')
            val command = line.substringAfter(' ')
            commands += command
            return "$id ok"
        }

        override fun state(): LinkState = linkState
        override fun close() {
            linkState = LinkState.DISCONNECTED
        }

        fun pingCount(): Int = commands.count { it == "ping" }
    }

    private data class SessionHarness(
        val session: BleBridgeSession,
        val transport: BleGattTransport,
        val hidTransport: RecordingHidTransport,
        val states: CopyOnWriteArrayList<String>,
        val device: android.bluetooth.BluetoothDevice,
    )

    private fun buildSession(
        connectTransport: (BleGattTransport) -> Boolean = { true },
        heartbeatIntervalMs: Long = 10L,
        reconnectDelayMs: Long = 5L,
        tracker: PeripheralConnectFailureTracker? = null,
        delays: MutableList<Long>? = null,
        messages: MutableList<String>? = null,
        sleeper: ((Long) -> Unit)? = null,
        onConnectFailureOverride: ((BleGattConnectFailure?) -> String?)? = null,
        onStateChangedHook: ((String) -> Unit)? = null,
        onReconnectAttemptFailedHook: ((String) -> Unit)? = null,
    ): SessionHarness {
        val app = RuntimeEnvironment.getApplication()
        val device = app.getSystemService(BluetoothManager::class.java).adapter
            .getRemoteDevice("AA:BB:CC:DD:EE:71")
        val transport = BleGattTransport(app)
        val discovery = BleDeviceDiscovery(app)
        val hidTransport = RecordingHidTransport()
        val client = BleHidClient(hidTransport)
        val states = CopyOnWriteArrayList<String>()
        val session = BleBridgeSession(
            transport = transport,
            discovery = discovery,
            reconnectDelayMs = reconnectDelayMs,
            resolveReconnectDevice = { device },
            connectTransport = { connectTransport(transport) },
            onStateChanged = { state ->
                states += state
                onStateChangedHook?.invoke(state)
            },
            heartbeatIntervalMs = heartbeatIntervalMs,
            reconnectDelayForAttempt = { attempt ->
                val delay = sessionReconnectDelayForAttempt(attempt, reconnectDelayMs, tracker)
                delays?.add(delay)
                delay
            },
            reconnectSleeper = sleeper ?: { delay -> Thread.sleep(delay) },
            onConnectFailure = { failure ->
                onConnectFailureOverride?.invoke(failure) ?: tracker?.onConnectFailure(failure)
            },
            onConnectSuccess = { tracker?.onConnectSuccess() },
            onReconnectAttemptFailed = { message ->
                messages?.add(message)
                onReconnectAttemptFailedHook?.invoke(message)
            },
        )
        ReflectionHelpers.setField(session, "client", client)
        return SessionHarness(session, transport, hidTransport, states, device)
    }

    private fun waitUntil(timeoutMs: Long = 2_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    @Test
    fun `session connect starts heartbeat ping and disconnect or close stops it`() {
        val harness = buildSession()
        harness.session.autoReconnectEnabled = false
        try {
            assertTrue(harness.session.connect(harness.device))
            waitUntil { harness.hidTransport.pingCount() >= 1 }
            harness.transport.onDisconnected?.invoke()
            assertEquals(listOf("connected", "disconnected"), harness.states.toList())
            Thread.sleep(25)
            val stoppedAt = harness.hidTransport.pingCount()
            Thread.sleep(60)
            assertEquals("断连后心跳必须停止且不再发送", stoppedAt, harness.hidTransport.pingCount())

            assertTrue(harness.session.connect(harness.device))
            waitUntil { harness.hidTransport.pingCount() > stoppedAt }
            harness.session.close()
            Thread.sleep(25)
            val closedAt = harness.hidTransport.pingCount()
            Thread.sleep(60)
            assertEquals("close 后心跳必须停止且不再发送", closedAt, harness.hidTransport.pingCount())
        } finally {
            harness.session.close()
        }
    }

    @Test
    fun `session reconnect failed keeps heartbeat stopped and reconnect success restarts it`() {
        var allowConnect = true
        val failedHarness = buildSession(connectTransport = { allowConnect })
        try {
            assertTrue(failedHarness.session.connect(failedHarness.device))
            waitUntil { failedHarness.hidTransport.pingCount() >= 1 }
            allowConnect = false
            failedHarness.transport.onDisconnected?.invoke()
            waitUntil { failedHarness.states.contains("reconnect_failed") }
            Thread.sleep(25)
            val failedAt = failedHarness.hidTransport.pingCount()
            Thread.sleep(60)
            assertEquals("重连失败后心跳不得重启", failedAt, failedHarness.hidTransport.pingCount())
        } finally {
            failedHarness.session.close()
        }

        val recoveredHarness = buildSession(connectTransport = { true })
        try {
            assertTrue(recoveredHarness.session.connect(recoveredHarness.device))
            waitUntil { recoveredHarness.hidTransport.pingCount() >= 1 }
            recoveredHarness.transport.onDisconnected?.invoke()
            waitUntil { recoveredHarness.states.contains("reconnected") }
            val beforePing = recoveredHarness.hidTransport.pingCount()
            waitUntil { recoveredHarness.hidTransport.pingCount() > beforePing }
        } finally {
            recoveredHarness.session.close()
        }
    }

    @Test
    fun `session reconnect applies mounted mtu diagnostics exact backoff and resets on success`() {
        val tracker = PeripheralConnectFailureTracker(hidInputMounted = { true })
        val delays = CopyOnWriteArrayList<Long>()
        val messages = CopyOnWriteArrayList<String>()
        var allowConnect = true
        val harness = buildSession(
            connectTransport = { transport ->
                if (allowConnect) {
                    true
                } else {
                    ReflectionHelpers.setField(
                        transport,
                        "lastConnectFailure",
                        BleGattConnectFailure.MTU_TIMEOUT,
                    )
                    false
                }
            },
            heartbeatIntervalMs = 0L,
            reconnectDelayMs = BleControlGatt.RECONNECT_DELAY_MS,
            tracker = tracker,
            delays = delays,
            messages = messages,
            sleeper = {},
        )
        try {
            assertTrue(harness.session.connect(harness.device))
            allowConnect = false
            harness.transport.onDisconnected?.invoke()
            waitUntil { harness.states.contains("reconnect_failed") }
            assertEquals(
                "重连退避必须按连续 MTU 超时逐档精确递增",
                listOf(1_000L, 15_000L, 30_000L),
                delays.toList(),
            )
            assertEquals(3, tracker.consecutiveMtuTimeouts)
            assertEquals(3, messages.size)
            assertEquals(PeripheralConnectFailureTracker.FIRST_MTU_TIMEOUT_MESSAGE, messages[0])
            assertEquals(PeripheralConnectFailureTracker.PERSISTENT_MTU_TIMEOUT_MESSAGE, messages[1])
            assertEquals(PeripheralConnectFailureTracker.PERSISTENT_MTU_TIMEOUT_MESSAGE, messages[2])

            allowConnect = true
            assertTrue(harness.session.connect(harness.device))
            assertEquals("重连会话成功必须清零连续 MTU 超时计数", 0, tracker.consecutiveMtuTimeouts)
        } finally {
            harness.session.close()
        }
    }
    @Test
    fun `session close during blocked reconnect attempt discards failure count and callback`() {
        val tracker = PeripheralConnectFailureTracker(hidInputMounted = { true })
        val delays = CopyOnWriteArrayList<Long>()
        val messages = CopyOnWriteArrayList<String>()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        var attempts = 0
        val harness = buildSession(
            connectTransport = { transport ->
                attempts += 1
                if (attempts == 1) {
                    true
                } else {
                    entered.countDown()
                    try {
                        release.await(2, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        // 模拟 close() 中断后阻塞中的 transport.connect 返回 false。
                    }
                    ReflectionHelpers.setField(
                        transport,
                        "lastConnectFailure",
                        BleGattConnectFailure.MTU_TIMEOUT,
                    )
                    false
                }
            },
            heartbeatIntervalMs = 0L,
            reconnectDelayMs = BleControlGatt.RECONNECT_DELAY_MS,
            tracker = tracker,
            delays = delays,
            messages = messages,
            sleeper = {},
        )
        try {
            assertTrue(harness.session.connect(harness.device))
            harness.transport.onDisconnected?.invoke()
            assertTrue("自动重连应进入阻塞的 connectTransport", entered.await(1, TimeUnit.SECONDS))
            harness.session.close()
            release.countDown()
            Thread.sleep(60)
            assertEquals("关闭后不得把在途失败写回计数", 0, tracker.consecutiveMtuTimeouts)
            assertEquals("关闭后不得写回 lastConnectError", null, harness.session.lastConnectError)
            assertTrue("关闭后不得再回调失败文案", messages.isEmpty())
            assertEquals(listOf("connected", "disconnected"), harness.states.toList())
        } finally {
            release.countDown()
            harness.session.close()
        }
    }


    @Test
    fun `session close waits for in-flight reconnect failure writeback under state lock`() {
        val tracker = PeripheralConnectFailureTracker(hidInputMounted = { true })
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val closeDone = java.util.concurrent.CountDownLatch(1)
        val messages = CopyOnWriteArrayList<String>()
        var allowConnect = true
        val harness = buildSession(
            connectTransport = { transport ->
                if (allowConnect) {
                    true
                } else {
                    ReflectionHelpers.setField(
                        transport,
                        "lastConnectFailure",
                        BleGattConnectFailure.MTU_TIMEOUT,
                    )
                    false
                }
            },
            heartbeatIntervalMs = 0L,
            reconnectDelayMs = 5L,
            tracker = tracker,
            messages = messages,
            sleeper = {},
            onConnectFailureOverride = { failure ->
                entered.countDown()
                try {
                    release.await(2, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    // 测试收尾释放阻塞
                }
                tracker.onConnectFailure(failure)
            },
        )
        try {
            assertTrue(harness.session.connect(harness.device))
            allowConnect = false
            harness.transport.onDisconnected?.invoke()
            assertTrue("重连失败写回应进入回调", entered.await(1, TimeUnit.SECONDS))
            val closer = Thread {
                harness.session.close()
                closeDone.countDown()
            }
            closer.start()
            assertFalse(
                "close 必须等待在途失败写回完成后再置位关闭",
                closeDone.await(150, TimeUnit.MILLISECONDS),
            )
            release.countDown()
            assertTrue("写回释放后 close 应完成", closeDone.await(1, TimeUnit.SECONDS))
            closer.join(1_000)
            val countAfterClose = tracker.consecutiveMtuTimeouts
            val messagesAfterClose = messages.size
            val errorAfterClose = harness.session.lastConnectError
            assertTrue("先进入的失败写回应至少完成一次计数", countAfterClose >= 1)
            assertTrue("先进入的失败写回应完成失败文案回调", messagesAfterClose >= 1)
            assertTrue("先进入的失败写回应写入 lastConnectError", errorAfterClose != null)
            Thread.sleep(60)
            assertEquals("close 完成后不得再写回计数", countAfterClose, tracker.consecutiveMtuTimeouts)
            assertEquals("close 完成后不得再回调失败文案", messagesAfterClose, messages.size)
            assertEquals("close 完成后不得再写回 lastConnectError", errorAfterClose, harness.session.lastConnectError)
        } finally {
            release.countDown()
            harness.session.close()
        }
    }



    private fun assertAutoReconnectStateCallbackDoesNotDeadlockAgainstHostLock(
        targetState: String,
        allowReconnect: (Int) -> Boolean,
    ) {
        val hostLock = Any()
        val hostLockHeld = java.util.concurrent.CountDownLatch(1)
        val callbackEntered = java.util.concurrent.CountDownLatch(1)
        val callbackDone = java.util.concurrent.CountDownLatch(1)
        val closeDone = java.util.concurrent.CountDownLatch(1)
        var attempts = 0
        val harness = buildSession(
            connectTransport = {
                attempts += 1
                attempts == 1 || allowReconnect(attempts - 1)
            },
            heartbeatIntervalMs = 0L,
            reconnectDelayMs = 5L,
            sleeper = {},
            onStateChangedHook = { state ->
                if (state == targetState) {
                    callbackEntered.countDown()
                    synchronized(hostLock) {
                        callbackDone.countDown()
                    }
                }
            },
        )
        try {
            assertTrue(harness.session.connect(harness.device))
            val hostThread = Thread {
                synchronized(hostLock) {
                    hostLockHeld.countDown()
                    try {
                        callbackEntered.await(2, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    harness.session.close()
                    closeDone.countDown()
                }
            }
            hostThread.start()
            assertTrue("宿主线程应已持有宿主锁", hostLockHeld.await(1, TimeUnit.SECONDS))
            harness.transport.onDisconnected?.invoke()
            assertTrue(
                "自动重连状态回调必须能在宿主持锁时完成，不得与 close() 互锁",
                closeDone.await(2, TimeUnit.SECONDS),
            )
            assertTrue("状态回调应恢复并退出宿主锁", callbackDone.await(2, TimeUnit.SECONDS))
            hostThread.join(1_000)
            assertFalse("宿主线程不得挂起", hostThread.isAlive)
        } finally {
            harness.session.close()
        }
    }

    @Test
    fun `reconnect failed callback does not hold session lock against host lock`() {
        assertAutoReconnectStateCallbackDoesNotDeadlockAgainstHostLock("reconnect_failed") { false }
    }

    @Test
    fun `reconnected callback does not hold session lock against host lock`() {
        assertAutoReconnectStateCallbackDoesNotDeadlockAgainstHostLock("reconnected") { true }
    }

    @Test
    fun `session reconnect exception path writes default failure message and resets on success`() {
        val tracker = PeripheralConnectFailureTracker(hidInputMounted = { true })
        val messages = CopyOnWriteArrayList<String>()
        val callbackConnectedStates = CopyOnWriteArrayList<Boolean>()
        var attempts = 0
        var failReconnect = true
        var capturedTransport: BleGattTransport? = null
        val harness = buildSession(
            connectTransport = { transport ->
                capturedTransport = transport
                attempts += 1
                if (attempts == 1 || !failReconnect) {
                    true
                } else {
                    throw IllegalStateException("connect boom")
                }
            },
            heartbeatIntervalMs = 0L,
            reconnectDelayMs = 5L,
            tracker = tracker,
            messages = messages,
            sleeper = {},
            onReconnectAttemptFailedHook = {
                val connected = ReflectionHelpers.getField<java.util.concurrent.atomic.AtomicBoolean>(
                    capturedTransport!!,
                    "connected",
                )
                callbackConnectedStates += connected.get()
            },
        )
        try {
            assertTrue(harness.session.connect(harness.device))
            val connected = ReflectionHelpers.getField<java.util.concurrent.atomic.AtomicBoolean>(
                capturedTransport!!,
                "connected",
            )
            connected.set(true)
            harness.transport.onDisconnected?.invoke()
            waitUntil { harness.states.contains("reconnect_failed") }
            assertEquals(0, tracker.consecutiveMtuTimeouts)
            assertEquals(3, messages.size)
            assertTrue(
                "异常兜底重连失败应保持默认配对提示文案",
                messages.all { it == "请先在系统蓝牙中配对 obot 设备并确保外设上电" },
            )
            assertEquals(null, harness.session.lastConnectError)
            assertEquals(
                "异常写回回调先于 transport.close 且 close 已调用",
                listOf(true, false, false),
                callbackConnectedStates.toList(),
            )
            assertFalse("异常兜底后 transport 已关闭", connected.get())

            tracker.onConnectFailure(com.obot.app.bridge.BleGattConnectFailure.MTU_TIMEOUT)
            assertEquals(1, tracker.consecutiveMtuTimeouts)
            failReconnect = false
            assertTrue(harness.session.connect(harness.device))
            assertEquals(0, tracker.consecutiveMtuTimeouts)
            assertEquals(null, harness.session.lastConnectError)
        } finally {
            harness.session.close()
        }
    }
}