package com.obot.app.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class BleHidClientTest {

    private class FakeTransport(
        private val identity: PeripheralIdentity? = PeripheralIdentity("AA:BB:CC:DD:EE:01", "obot HID"),
    ) : HidTransport {
        var state = LinkState.CONNECTED
        val writes = mutableListOf<String>()
        var replies = mutableMapOf<String, String>()
        var rawReplies = mutableMapOf<String, String>()
        var failNext = false
        var onWrite: ((String) -> Unit)? = null

        override fun write(line: String): String {
            writes.add(line)
            onWrite?.invoke(line)
            if (failNext) {
                failNext = false
                throw IOException("transport down")
            }
            rawReplies[line]?.let { return it }
            val id = line.substringBefore(' ')
            if (line == "hello") {
                return replies[line] ?: "ok hello"
            }
            val payload = replies[line] ?: "ok"
            return "$id $payload"
        }

        override fun state(): LinkState = state

        override fun peripheralIdentity(): PeripheralIdentity? = identity

        override fun close() {
            state = LinkState.DISCONNECTED
        }
    }

    private fun connectedClient(
        transport: FakeTransport,
        maxPending: Int = 4,
    ): BleHidClient {
        transport.replies["hello"] = "ok hello"
        val client = BleHidClient(transport, maxPending)
        client.connect()
        return client
    }

    @Test
    fun `connect refuses when board rejects hello`() {
        val transport = FakeTransport()
        transport.replies["hello"] = "err denied"
        val client = BleHidClient(transport, maxPending = 4)
        try {
            client.connect()
            fail("板子拒绝 hello 应鉴权失败")
        } catch (e: HidLinkException) {
            assertTrue(e.message!!.contains("鉴权失败"))
        }
        assertTrue(!client.connected)
    }

    @Test
    fun `send uses increasing ids and exposes unified statusInfo and peripheral identity`() {
        val transport = FakeTransport()
        val client = connectedClient(transport)
        transport.replies["2 status"] =
            "ok {\"mode\":\"ble_rel\",\"usb\":\"asleep\",\"ble\":\"ok\",\"ble_abs\":true,\"path_guard\":true,\"keyboard\":false}"

        assertEquals("ok", client.send("ping"))
        val info = client.statusInfo()
        assertEquals(HidMode.BLE_REL, info.mode)
        assertTrue(info.bleAbsCapable)
        assertTrue(info.pathGuard)
        assertEquals(PeripheralIdentity("AA:BB:CC:DD:EE:01", "obot HID"), client.peripheralIdentity)
        assertEquals("hello", transport.writes[0])
        assertEquals("1 ping", transport.writes[1])
        assertEquals("2 status", transport.writes[2])
    }

    @Test
    fun `transport failure refuses next command until reconnect and reset`() {
        val transport = FakeTransport()
        val client = connectedClient(transport)
        transport.failNext = true

        try {
            client.send("ping")
            fail("传输失败应抛异常")
        } catch (_: HidLinkException) {
        }
        assertTrue(!client.connected)
        try {
            client.send("ping")
            fail("断连后应拒绝指令")
        } catch (e: HidLinkException) {
            assertTrue(e.message!!.contains("链路不可用"))
        }

        client.connect()
        assertTrue(transport.writes.any { it.endsWith(" reset") })
        assertEquals("ok", client.send("ping"))
    }

    @Test
    fun `emergency stop clears queue and sends physical release reset`() {
        val transport = FakeTransport()
        val client = connectedClient(transport)
        client.emergencyStop()
        assertTrue(transport.writes.last().endsWith(" reset"))
    }

    @Test
    fun `emergency stop writes reset while a normal gesture awaits its reply`() {
        val gestureWritten = CountDownLatch(1)
        val gestureComplete = CountDownLatch(1)
        val resetWritten = CountDownLatch(1)
        val transport = object : HidTransport {
            override fun write(line: String): String {
                if (line.startsWith("hello")) return "ok hello"
                if (line.endsWith("reset")) error("急停不能走普通指令通道")
                gestureWritten.countDown()
                check(gestureComplete.await(5, TimeUnit.SECONDS))
                return "${line.substringBefore(' ')} ok"
            }

            override fun writeEmergency(line: String): String {
                check(line.endsWith(" reset"))
                resetWritten.countDown()
                return "${line.substringBefore(' ')} ok"
            }

            override fun state() = LinkState.CONNECTED
            override fun close() = Unit
        }
        val client = BleHidClient(transport, maxPending = 1).apply { connect() }
        val gesture = thread { client.send("hold 8000 9000 5000") }
        try {
            assertTrue(gestureWritten.await(2, TimeUnit.SECONDS))
            client.emergencyStop()
            assertEquals(0L, resetWritten.count)
            assertEquals(0, client.pendingCount)
            assertTrue(gesture.isAlive)
        } finally {
            gestureComplete.countDown()
            gesture.join(2_000)
        }
    }

    @Test
    fun `emergency invalidates a command admitted before it reaches the transport`() {
        val admitted = CountDownLatch(1)
        val continueWrite = CountDownLatch(1)
        val transport = object : HidTransport {
            val wireCommands = mutableListOf<String>()

            override fun write(line: String): String {
                if (line.startsWith("hello")) return "ok hello"
                wireCommands.add(line.substringAfter(' '))
                return "${line.substringBefore(' ')} ok"
            }

            override fun writeCurrent(line: String, isCurrent: () -> Boolean): String {
                admitted.countDown()
                check(continueWrite.await(3, TimeUnit.SECONDS))
                return super.writeCurrent(line, isCurrent)
            }

            override fun state() = LinkState.CONNECTED
            override fun close() = Unit
        }
        val client = BleHidClient(transport).apply { connect() }
        val pending = java.util.concurrent.FutureTask { runCatching { client.send("press") } }
        thread { pending.run() }
        try {
            assertTrue(admitted.await(2, TimeUnit.SECONDS))
            client.emergencyStop()
        } finally {
            continueWrite.countDown()
        }
        assertTrue(pending.get(2, TimeUnit.SECONDS).isFailure)
        assertEquals(listOf("reset"), transport.wireCommands)
    }

    @Test
    fun `idle disconnect then reconnect sends release reset`() {
        val transport = FakeTransport()
        val client = connectedClient(transport)
        val before = transport.writes.size

        client.onDisconnected()
        assertTrue(!client.connected)
        assertTrue(transport.writes.size == before)

        client.connect()
        assertTrue(transport.writes.any { it.endsWith(" reset") })
        assertEquals("ok", client.send("ping"))
    }

    @Test
    fun `pending queue rejects overlapping commands under unified status`() {
        val transport = FakeTransport()
        val client = connectedClient(transport, maxPending = 1)
        var reentered = false
        transport.onWrite = { line ->
            if (line == "1 status" && !reentered) {
                reentered = true
                try {
                    client.send("ping")
                    fail("重叠指令应被队列上限拒绝")
                } catch (e: HidLinkException) {
                    assertTrue(e.message!!.contains("队列"))
                }
            }
        }
        transport.replies["1 status"] =
            "ok {\"mode\":\"usb_abs\",\"usb\":\"ok\",\"ble\":\"unavailable\",\"ble_abs\":true,\"path_guard\":true,\"keyboard\":false}"
        assertEquals(HidMode.USB_ABS, client.status())
    }

    @Test
    fun `unpair sends authenticated unpair command and closes logical session`() {
        val transport = FakeTransport()
        val client = connectedClient(transport)
        assertTrue(client.unpair())
        assertEquals("1 unpair", transport.writes.last())
        assertTrue(!client.connected)
        // 解绑成功后下一次重新连入不再先发送多余的 reset
        client.connect()
        assertEquals(listOf("hello", "1 unpair", "hello"), transport.writes)
    }

    @Test
    fun `unpair throws and restores reset on reconnect when firmware returns error`() {
        val transport = FakeTransport()
        val client = connectedClient(transport)
        transport.replies["1 unpair"] = "err unpair failed"
        try {
            client.unpair()
            fail("固件返回 err unpair failed 时 unpair 应抛异常")
        } catch (e: HidLinkException) {
            assertTrue(e.message!!.contains("unpair failed"))
        }
        client.onDisconnected()
        client.connect()
        assertEquals("2 reset", transport.writes.last())
    }

    @Test
    fun `unpair re-authenticates once when firmware idle session times out with err auth`() {
        val transport = FakeTransport()
        val client = connectedClient(transport, maxPending = 1)
        transport.rawReplies["1 unpair"] = "err auth"

        assertTrue(client.unpair())
        assertEquals(
            listOf("hello", "1 unpair", "hello", "2 unpair"),
            transport.writes
        )
        assertTrue(!client.connected)
    }

    @Test
    fun `in-gesture command refuses silent re-auth on err auth and marks disconnected`() {
        val transport = FakeTransport()
        val client = connectedClient(transport)
        transport.rawReplies["1 in_mode ble_abs tap 500 500"] = "err auth"

        try {
            client.sendInGesture("in_mode ble_abs tap 500 500", client.stopEpoch)
            fail("手势途中会话失效不应静默续签")
        } catch (e: HidLinkException) {
            assertTrue(e.message!!.contains("鉴权"))
        }
        assertEquals(listOf("hello", "1 in_mode ble_abs tap 500 500"), transport.writes)
        assertTrue(!client.connected)
    }

    @Test
    fun `persistent err auth fails after single re-auth attempt without looping`() {
        val transport = FakeTransport()
        val client = connectedClient(transport)
        transport.rawReplies["1 status"] = "err auth"
        transport.rawReplies["2 status"] = "err auth"

        try {
            client.send("status")
            fail("二次 err auth 应失败退出")
        } catch (e: HidLinkException) {
            assertTrue(e.message!!.contains("鉴权"))
        }
        assertEquals(
            listOf("hello", "1 status", "hello", "2 status"),
            transport.writes
        )
        assertTrue(!client.connected)
    }

    @Test
    fun `silent re-auth keeps connected true during handshake and cancels if emergencyStop intervenes`() {
        val helloStarted = CountDownLatch(1)
        val allowHelloFinish = CountDownLatch(1)
        val connectedDuringHandshake: Boolean
        val transport = object : HidTransport {
            val writes = mutableListOf<String>()
            var hellos = 0

            override fun write(line: String): String {
                writes.add(line)
                if (line == "hello") {
                    hellos++
                    if (hellos == 2) {
                        helloStarted.countDown()
                        check(allowHelloFinish.await(3, TimeUnit.SECONDS))
                    }
                    return "ok hello"
                }
                if (line == "1 ping") return "err auth"
                return "${line.substringBefore(' ')} ok"
            }

            override fun state() = LinkState.CONNECTED
            override fun close() = Unit
        }
        val client = BleHidClient(transport).apply { connect() }
        val pingTask = java.util.concurrent.FutureTask { runCatching { client.send("ping") } }
        thread { pingTask.run() }
        assertTrue(helloStarted.await(2, TimeUnit.SECONDS))
        connectedDuringHandshake = client.connected
        client.emergencyStop()
        allowHelloFinish.countDown()

        val result = pingTask.get(2, TimeUnit.SECONDS)
        assertTrue("重鉴权握手期间 connected 不应抖动为 false", connectedDuringHandshake)
        assertTrue("途中被 emergencyStop 打断的普通指令不应重发", result.isFailure)
        assertEquals(
            listOf("hello", "1 ping", "hello", "2 reset"),
            transport.writes
        )
    }

    @Test
    fun `concurrent err auth performs single re-hello and retries cleanly`() {
        val bothHitErrAuth = CountDownLatch(2)
        val releaseHello = CountDownLatch(1)
        val transport = object : HidTransport {
            val writes = mutableListOf<String>()
            var hellos = 0
            @Volatile var reauthComplete = false

            override fun write(line: String): String {
                synchronized(writes) { writes.add(line) }
                if (line == "hello") {
                    val count = synchronized(writes) { ++hellos }
                    if (count == 2) {
                        check(releaseHello.await(3, TimeUnit.SECONDS))
                        reauthComplete = true
                    }
                    return "ok hello"
                }
                if (line.endsWith("ping") && !reauthComplete) {
                    bothHitErrAuth.countDown()
                    return "err auth"
                }
                return "${line.substringBefore(' ')} ok"
            }

            override fun state() = LinkState.CONNECTED
            override fun close() = Unit
        }
        val client = BleHidClient(transport, maxPending = 2).apply { connect() }
        val t1 = java.util.concurrent.FutureTask { client.send("ping") }
        val t2 = java.util.concurrent.FutureTask { client.send("ping") }
        thread { t1.run() }
        thread { t2.run() }
        assertTrue("两路并发 ping 都应先命中 err auth", bothHitErrAuth.await(2, TimeUnit.SECONDS))
        releaseHello.countDown()

        assertEquals("ok", t1.get(3, TimeUnit.SECONDS))
        assertEquals("ok", t2.get(3, TimeUnit.SECONDS))
        assertEquals(2, transport.hellos)
        assertEquals(4, transport.writes.count { it.endsWith("ping") })
    }

    @Test
    fun `failed reset during reconnect preserves resetOnReconnect for next connect`() {
        val transport = FakeTransport()
        val client = connectedClient(transport)
        client.onDisconnected()
        transport.rawReplies["1 reset"] = "err auth"

        try {
            client.connect()
            fail("reset 失败时重连应报错中止")
        } catch (_: HidLinkException) {
        }
        assertTrue(!client.connected)

        transport.rawReplies.remove("1 reset")
        client.connect()
        assertEquals(
            listOf(
                "hello",
                "hello",
                "1 reset",
                "hello",
                "2 reset",
            ),
            transport.writes
        )
        assertTrue(client.connected)
    }

    @Test
    fun `empty token build sends a bare hello`() {
        val transport = FakeTransport()
        transport.rawReplies["hello"] = "ok hello"
        val client = BleHidClient(transport, maxPending = 4)
        client.connect()
        assertEquals(listOf("hello"), transport.writes)
        assertTrue(client.connected)
    }

    @Test
    fun `connect retries hello on transient rejection on same encrypted link and succeeds`() {
        val sleeps = mutableListOf<Long>()
        var helloAttempt = 0
        val transport = object : HidTransport {
            val writes = mutableListOf<String>()
            override fun write(line: String): String {
                writes.add(line)
                if (line == "hello") {
                    helloAttempt++
                    return if (helloAttempt < 3) "err auth" else "ok hello"
                }
                return "${line.substringBefore(' ')} ok"
            }

            override fun state(): LinkState = LinkState.CONNECTED
            override fun close() = Unit
        }
        val client = BleHidClient(
            transport = transport,
            helloMaxAttempts = 4,
            helloRetryDelayMs = 250L,
            sleeper = { sleeps.add(it) },
        )
        client.connect()
        assertTrue(client.connected)
        assertEquals(0, client.disconnectCount)
        assertEquals(listOf("hello", "hello", "hello"), transport.writes)
        assertEquals(listOf(250L, 250L), sleeps)
        assertEquals("ok", client.send("ping"))
    }

    @Test
    fun `connect retries hello on transient write error while link stays connected`() {
        val sleeps = mutableListOf<Long>()
        var attempts = 0
        val transport = object : HidTransport {
            val writes = mutableListOf<String>()
            override fun write(line: String): String {
                writes.add(line)
                attempts++
                if (attempts == 1) throw HidLinkException("GATT 写入失败（状态 15）")
                return "ok hello"
            }

            override fun state(): LinkState = LinkState.CONNECTED
            override fun close() = Unit
        }
        val client = BleHidClient(
            transport = transport,
            helloMaxAttempts = 4,
            helloRetryDelayMs = 200L,
            sleeper = { sleeps.add(it) },
        )
        client.connect()
        assertTrue(client.connected)
        assertEquals(listOf("hello", "hello"), transport.writes)
        assertEquals(listOf(200L), sleeps)
    }

    @Test
    fun `connect stops retrying hello immediately when link disconnects`() {
        val sleeps = mutableListOf<Long>()
        val transport = object : HidTransport {
            var currentState = LinkState.CONNECTED
            val writes = mutableListOf<String>()
            override fun write(line: String): String {
                writes.add(line)
                currentState = LinkState.DISCONNECTED
                return "err auth"
            }

            override fun state(): LinkState = currentState
            override fun close() {
                currentState = LinkState.DISCONNECTED
            }
        }
        val client = BleHidClient(
            transport = transport,
            helloMaxAttempts = 4,
            helloRetryDelayMs = 250L,
            sleeper = { sleeps.add(it) },
        )
        try {
            client.connect()
            fail("链路已断时应立即失败")
        } catch (e: HidLinkException) {
            assertTrue(e.message!!.contains("鉴权失败"))
        }
        assertEquals(listOf("hello"), transport.writes)
        assertTrue(sleeps.isEmpty())
        assertTrue(!client.connected)
    }

    @Test
    fun `connect exhausts bounded hello retries and marks disconnected`() {
        val sleeps = mutableListOf<Long>()
        val transport = FakeTransport()
        transport.replies["hello"] = "err auth"
        val client = BleHidClient(
            transport = transport,
            helloMaxAttempts = 4,
            helloRetryDelayMs = 150L,
            sleeper = { sleeps.add(it) },
        )
        try {
            client.connect()
            fail("持续拒绝应有界失败")
        } catch (e: HidLinkException) {
            assertTrue(e.message!!.contains("鉴权失败"))
        }
        assertEquals(listOf("hello", "hello", "hello", "hello"), transport.writes)
        assertEquals(listOf(150L, 150L, 150L), sleeps)
        assertTrue(!client.connected)
    }
}
