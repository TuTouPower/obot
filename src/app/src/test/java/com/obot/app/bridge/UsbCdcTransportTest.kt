package com.obot.app.bridge

import com.obot.app.executor.PointerExecutor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * `UsbCdcTransport` over the fake CDC composite: handshake, framing, pointer
 * calls with Bluetooth absent, and the overlong/timeout/detach failure paths.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class UsbCdcTransportTest {

    private fun connectedClient(
        endpoint: FakeUsbFirmwareEndpoint,
        replyTimeoutMs: Long = 2_000,
    ): Pair<UsbCdcTransport, BleHidClient> {
        val transport = UsbCdcTransport(endpoint, replyTimeoutMs = replyTimeoutMs)
        assertTrue(transport.connect())
        val client = BleHidClient(transport)
        client.connect()
        return transport to client
    }

    private fun startWrite(transport: UsbCdcTransport, line: String): FutureTask<String> {
        val task = FutureTask { transport.write(line) }
        Thread(task, "usb-write").start()
        return task
    }

    @Test
    fun `handshake and status run over usb cdc with no bluetooth`() {
        val endpoint = FakeUsbFirmwareEndpoint()
        val (transport, client) = connectedClient(endpoint)

        assertEquals(LinkState.CONNECTED, transport.state())
        assertEquals("hello", endpoint.writes.first())

        val status = client.statusInfo()
        assertEquals(HidMode.USB_ABS, status.mode)
        assertEquals(ControlTransport.USB_CDC, status.transport)
        assertTrue(status.hidReady)
        transport.close()
    }

    @Test
    fun `pointer executor taps and swipes on usb abs without bluetooth`() {
        val endpoint = FakeUsbFirmwareEndpoint()
        val (transport, client) = connectedClient(endpoint)
        val executor = PointerExecutor(
            client = client,
            systemBleHidReadyProvider = { false },
            screenSizeProvider = { 1080 to 2400 },
            sleeper = {},
        )

        executor.tap(500, 500)
        executor.swipe(500, 800, 500, 300, 300)

        assertTrue(endpoint.writes.any { it.endsWith("in_mode usb_abs tap 16384 16384") })
        assertTrue(endpoint.writes.any { it.endsWith("in_mode usb_abs swipe 16384 26214 16384 9830 300") })
        assertTrue("USB 链路不得下发蓝牙模式切换", endpoint.writes.none { it.contains("ble_mode") })
        transport.close()
    }

    @Test
    fun `split and coalesced usb packets still resolve their own replies`() {
        val endpoint = FakeUsbFirmwareEndpoint(autoReply = false)
        val transport = UsbCdcTransport(endpoint, replyTimeoutMs = 2_000)
        assertTrue(transport.connect())

        val first = startWrite(transport, "1 ping")
        waitUntil { transport.pendingCount() == 1 }
        // One reply arriving as two USB packets.
        endpoint.pushChunk("1 o")
        endpoint.pushChunk("k\n")
        assertEquals("1 ok", first.get(3, TimeUnit.SECONDS))

        // Two replies coalesced into one USB packet, two waiters in flight.
        val second = startWrite(transport, "2 ping")
        val third = startWrite(transport, "3 ping")
        waitUntil { transport.pendingCount() == 2 }
        endpoint.pushChunk("2 ok\n3 ok\n")
        assertEquals("2 ok", second.get(3, TimeUnit.SECONDS))
        assertEquals("3 ok", third.get(3, TimeUnit.SECONDS))
        transport.close()
    }

    @Test
    fun `fake endpoint read blocks until the timeout instead of spinning`() {
        val endpoint = FakeUsbFirmwareEndpoint()
        assertTrue(endpoint.open())

        val startedAt = System.nanoTime()
        val count = endpoint.read(ByteArray(8), 120)
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

        assertEquals(-1, count)
        assertTrue("read 必须阻塞至超时，实际 ${elapsedMs}ms", elapsedMs >= 100)
        endpoint.close()
    }

    @Test
    fun `short usb write fails the link and notifies once`() {
        val endpoint = FakeUsbFirmwareEndpoint().apply { writeBytesLimit = 3 }
        val transport = UsbCdcTransport(endpoint, replyTimeoutMs = 500)
        val notified = CountDownLatch(1)
        transport.onDisconnected = { notified.countDown() }
        assertTrue(transport.connect())

        try {
            transport.write("1 ping")
            fail("expected HidLinkException")
        } catch (error: HidLinkException) {
            assertTrue(error.message!!.contains("USB 写入不完整"))
        }

        assertEquals(LinkState.DISCONNECTED, transport.state())
        assertTrue(notified.await(1, TimeUnit.SECONDS))
        transport.close()
    }

    @Test
    fun `id tagged rejection is delivered to its own waiter`() {
        val endpoint = FakeUsbFirmwareEndpoint(autoReply = false)
        val transport = UsbCdcTransport(endpoint, replyTimeoutMs = 1_000)
        assertTrue(transport.connect())

        val write = startWrite(transport, "1 in_mode ble_rel click")
        waitUntil { transport.pendingCount() == 1 }
        // The firmware tags syntax/auth rejections with the request id; the
        // reader must hand them to the matching waiter instead of stranding it.
        endpoint.pushChunk("1 err pointer path changed\n")

        assertEquals("1 err pointer path changed", write.get(2, TimeUnit.SECONDS))
        assertEquals(0, transport.pendingCount())
        transport.close()
    }

    @Test
    fun `expired usb session re-authenticates and retries without replug`() {
        val endpoint = FakeUsbFirmwareEndpoint()
        val (transport, client) = connectedClient(endpoint)
        // Bus suspend: the firmware drops the authenticated USB session.
        endpoint.resetAuth()

        val status = client.statusInfo()

        assertEquals(HidMode.USB_ABS, status.mode)
        assertEquals(2, endpoint.writes.count { it.startsWith("hello") })
        assertEquals("2 status", endpoint.writes.last { it.endsWith(" status") })
        assertEquals("ok", client.send("ping"))
        transport.close()
    }

    @Test
    fun `removed usb device trips the link without a detach broadcast`() {
        val endpoint = FakeUsbFirmwareEndpoint()
        val transport = UsbCdcTransport(endpoint, replyTimeoutMs = 400, readPollTimeoutMs = 50)
        val notified = CountDownLatch(1)
        transport.onDisconnected = { notified.countDown() }
        assertTrue(transport.connect())

        endpoint.simulateRemoval()

        assertTrue(notified.await(2, TimeUnit.SECONDS))
        assertEquals(LinkState.DISCONNECTED, transport.state())
        transport.close()
    }

    @Test
    fun `endpoint returning instant empty reads is declared dead instead of spinning`() {
        val reads = AtomicInteger()
        val endpoint = object : UsbSerialEndpoint {
            override val identity = PeripheralIdentity("usb:spin", "spin")
            override fun open(): Boolean = true
            override fun write(bytes: ByteArray): Int = bytes.size
            override fun read(buffer: ByteArray, timeoutMs: Int): Int {
                reads.incrementAndGet()
                return -1
            }
            override fun isAttached(): Boolean = true
            override fun close() = Unit
        }
        val transport = UsbCdcTransport(endpoint, replyTimeoutMs = 200, readPollTimeoutMs = 50)
        val notified = CountDownLatch(1)
        transport.onDisconnected = { notified.countDown() }
        assertTrue(transport.connect())

        assertTrue(notified.await(2, TimeUnit.SECONDS))

        assertEquals(LinkState.DISCONNECTED, transport.state())
        assertTrue("读线程不得无界自旋，实际 ${reads.get()} 次", reads.get() <= 10)
        transport.close()
    }

    @Test
    fun `overlong request fails before any usb write`() {
        val endpoint = FakeUsbFirmwareEndpoint()
        val (transport, _) = connectedClient(endpoint)
        val before = endpoint.writes.size
        try {
            transport.write("1 tap 1 2" + "x".repeat(600))
            fail("expected HidLinkException")
        } catch (error: HidLinkException) {
            assertTrue(error.message!!.contains("512"))
        }
        assertEquals(before, endpoint.writes.size)
        transport.close()
    }

    @Test
    fun `timeout throws HidLinkException and leaves no pending waiter`() {
        val endpoint = FakeUsbFirmwareEndpoint(autoReply = false)
        val transport = UsbCdcTransport(endpoint, replyTimeoutMs = 150)
        assertTrue(transport.connect())
        try {
            transport.write("1 ping")
            fail("expected HidLinkException")
        } catch (error: HidLinkException) {
            assertTrue(error.message!!.contains("超时"))
        }
        assertEquals(0, transport.pendingCount())
        transport.close()
    }

    @Test
    fun `unplug fails the link and notifies once`() {
        val endpoint = FakeUsbFirmwareEndpoint()
        val transport = UsbCdcTransport(endpoint, replyTimeoutMs = 400)
        val notified = CountDownLatch(1)
        var notifications = 0
        transport.onDisconnected = {
            notifications++
            notified.countDown()
        }
        assertTrue(transport.connect())
        endpoint.close()
        transport.finish()
        assertTrue(notified.await(1, TimeUnit.SECONDS))
        assertEquals(1, notifications)
        assertEquals(LinkState.DISCONNECTED, transport.state())
        try {
            transport.write("1 ping")
            fail("expected HidLinkException")
        } catch (_: HidLinkException) {
        }
        transport.close()
    }

    @Test
    fun `emergency write reaches the board while a gesture reply is pending`() {
        val endpoint = FakeUsbFirmwareEndpoint()
        endpoint.replyFilter = { line -> !line.contains("swipe") }
        val (transport, client) = connectedClient(endpoint)

        val gesture = FutureTask<Throwable?> {
            runCatching { client.send("in_mode usb_abs swipe 100 200 9000 10000 1200") }
                .exceptionOrNull()
        }
        Thread(gesture, "usb-gesture").start()
        waitUntil { endpoint.writes.any { it.contains("swipe") } }

        // The emergency frame is written without registering a reply waiter, so
        // it cannot block behind the gesture's own reply timeout.
        val startedAt = System.nanoTime()
        assertEquals("", transport.writeEmergency("2 reset"))
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        assertTrue("急停不得等待回复，实际 ${elapsedMs}ms", elapsedMs < 1_000)
        assertTrue(endpoint.writes.contains("2 reset"))

        endpoint.pushChunk("1 err gesture interrupted\n")
        val gestureError = gesture.get(3, TimeUnit.SECONDS)
        assertTrue(gestureError is HidLinkException)
        assertEquals(0, transport.pendingCount())
        transport.close()
    }

    @Test
    fun `reader passes the configured poll timeout to the endpoint`() {
        val timeouts = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val firstRead = CountDownLatch(1)
        val endpoint = object : UsbSerialEndpoint {
            override val identity = PeripheralIdentity("usb:poll", "poll")
            override fun open(): Boolean = true
            override fun write(bytes: ByteArray): Int = bytes.size
            override fun read(buffer: ByteArray, timeoutMs: Int): Int {
                timeouts += timeoutMs
                firstRead.countDown()
                Thread.sleep(5)
                return -1
            }
            override fun isAttached(): Boolean = true
            override fun close() = Unit
        }
        val transport = UsbCdcTransport(endpoint, readPollTimeoutMs = 137)
        assertTrue(transport.connect())

        assertTrue(firstRead.await(2, TimeUnit.SECONDS))
        assertEquals(
            "读线程必须把配置的轮询超时传给端点，否则退回 0 会自旋",
            setOf(137),
            timeouts.toSet(),
        )
        transport.close()
    }

    @Test
    fun `close joins the reader before closing the endpoint`() {
        val opened = java.util.concurrent.atomic.AtomicBoolean(true)
        val reading = java.util.concurrent.atomic.AtomicBoolean(false)
        val closedDuringRead = java.util.concurrent.atomic.AtomicBoolean(false)
        val endpoint = object : UsbSerialEndpoint {
            override val identity = PeripheralIdentity("usb:close-order", "close")
            override fun open(): Boolean {
                opened.set(true)
                return true
            }
            override fun write(bytes: ByteArray): Int = bytes.size
            override fun read(buffer: ByteArray, timeoutMs: Int): Int {
                reading.set(true)
                try {
                    val deadline = System.currentTimeMillis() + timeoutMs
                    while (System.currentTimeMillis() < deadline && opened.get()) Thread.sleep(5)
                    return -1
                } finally {
                    reading.set(false)
                }
            }
            override fun isAttached(): Boolean = true
            override fun close() {
                if (reading.get()) closedDuringRead.set(true)
                opened.set(false)
            }
        }
        val transport = UsbCdcTransport(endpoint, readPollTimeoutMs = 100)
        assertTrue(transport.connect())
        waitUntil { reading.get() }

        transport.close()

        assertFalse("关闭连接前必须等读线程离开 bulkTransfer", closedDuringRead.get())
        assertEquals(LinkState.DISCONNECTED, transport.state())
    }

    @Test
    fun `close force closes the endpoint when a read never honours the timeout`() {
        val opened = java.util.concurrent.atomic.AtomicBoolean(true)
        val reading = java.util.concurrent.atomic.AtomicBoolean(false)
        val closedDuringRead = java.util.concurrent.atomic.AtomicBoolean(false)
        val blockReads = java.util.concurrent.atomic.AtomicBoolean(true)
        val gate = Object()
        val endpoint = object : UsbSerialEndpoint {
            override val identity = PeripheralIdentity("usb:stuck-read", "stuck")
            override fun open(): Boolean {
                opened.set(true)
                blockReads.set(true)
                return true
            }
            override fun write(bytes: ByteArray): Int = bytes.size
            override fun read(buffer: ByteArray, timeoutMs: Int): Int {
                reading.set(true)
                try {
                    synchronized(gate) {
                        while (blockReads.get()) gate.wait(10)
                    }
                    return -1
                } finally {
                    reading.set(false)
                }
            }
            override fun isAttached(): Boolean = true
            override fun close() {
                if (reading.get()) closedDuringRead.set(true)
                opened.set(false)
                blockReads.set(false)
                synchronized(gate) { gate.notifyAll() }
            }
        }
        val transport = UsbCdcTransport(endpoint, readPollTimeoutMs = 100)
        assertTrue(transport.connect())
        waitUntil { reading.get() }

        val startedAt = System.currentTimeMillis()
        transport.close()
        val elapsed = System.currentTimeMillis() - startedAt

        assertTrue("close 必须有界返回，实际 ${elapsed}ms", elapsed < 2_000)
        assertTrue("读线程卡死时必须由关闭连接解锁", closedDuringRead.get())
        assertEquals(LinkState.DISCONNECTED, transport.state())
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        fail("condition not reached")
    }
}
