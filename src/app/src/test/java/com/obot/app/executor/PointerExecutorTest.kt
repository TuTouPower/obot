package com.obot.app.executor

import com.obot.app.bridge.BleHidClient
import com.obot.app.bridge.HidTransport
import com.obot.app.bridge.LinkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Retired legacy tests removed in t047 (replaced by unified guarded-path & firmware-home tests below):
 * - Legacy `abs`/`rel` unguarded commands, client-side double `move -656 -656 40` homing,
 *   and unused `cursorReader` closed-loop calibration tests were retired with those contracts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class PointerExecutorTest {

    private class FakeTransport(
        var mode: String = "usb_abs",
        var bleAbsCapable: Boolean = true,
        var pathGuard: Boolean = true,
    ) : HidTransport {
        var state = LinkState.CONNECTED
        val writes = mutableListOf<String>()
        val sent = mutableListOf<String>()

        override fun write(line: String): String {
            writes.add(line)
            if (line.startsWith("hello")) return "ok hello"
            val id = line.substringBefore(' ')
            val command = line.substringAfter(' ')
            sent.add(command)
            return if (command == "status") {
                """$id ok {"mode":"$mode","usb":"${if (mode == "usb_abs") "ok" else "asleep"}","ble":"${if (mode == "usb_abs") "unavailable" else "ok"}","ble_abs":$bleAbsCapable,"path_guard":$pathGuard,"keyboard":false}"""
            } else {
                "$id ok"
            }
        }

        override fun state(): LinkState = state

        override fun close() {
            state = LinkState.DISCONNECTED
        }
    }

    private fun fixture(
        mode: String = "usb_abs",
        bleAbsCapable: Boolean = true,
        pathGuard: Boolean = true,
        config: ExecutorConfig = ExecutorConfig(),
        screenSizeProvider: () -> Pair<Int, Int> = { config.width to config.height },
    ): Triple<FakeTransport, BleHidClient, PointerExecutor> {
        val transport = FakeTransport(mode = mode, bleAbsCapable = bleAbsCapable, pathGuard = pathGuard)
        val client = BleHidClient(transport, maxPending = 8)
        client.connect()
        val executor = PointerExecutor(
            client = client,
            config = config,
            sleeper = { },
            screenSizeProvider = screenSizeProvider,
            systemBleHidReadyProvider = { true },
        )
        return Triple(transport, client, executor)
    }

    @Test
    fun `usb_abs mode sends guarded in_mode tap hold and swipe directly`() {
        val (transport, _, executor) = fixture(mode = "usb_abs")
        executor.tap(500, 250)
        assertEquals("in_mode usb_abs tap 16384 8192", transport.sent.last())
        executor.longPress(100, 200, 800)
        assertEquals("in_mode usb_abs hold 3277 6553 800", transport.sent.last())
        executor.swipe(0, 0, 1000, 1000, 300)
        assertEquals("in_mode usb_abs swipe 0 0 32767 32767 300", transport.sent.last())
    }

    @Test
    fun `ble_rel mode uses firmware in_mode home then bounded moves and click`() {
        val (transport, _, executor) = fixture(mode = "ble_rel")
        executor.tap(500, 500)

        assertEquals("in_mode ble_rel home", transport.sent[1])
        assertTrue(transport.sent.any { it.startsWith("in_mode ble_rel move ") })
        assertEquals("in_mode ble_rel click", transport.sent.last())
    }

    @Test
    fun `unknown mode or missing path_guard aborts before any input command`() {
        val (unknownTransport, _, unknownExecutor) = fixture(mode = "unknown")
        try {
            unknownExecutor.tap(100, 100)
            fail("未知模式应中止")
        } catch (e: ExecutorAborted) {
            assertTrue("异常消息应明确指出未知模式，实际=${e.message}", e.message?.contains("未知") == true)
        }
        assertTrue(unknownTransport.sent.none { it.contains("click") || it.contains("tap ") })

        val (unguardedTransport, _, unguardedExecutor) = fixture(mode = "usb_abs", pathGuard = false)
        try {
            unguardedExecutor.tap(100, 100)
            fail("缺少 path_guard 的固件应被拒绝")
        } catch (e: ExecutorAborted) {
            assertTrue(e.message!!.contains("路径保护"))
        }
        assertTrue(unguardedTransport.sent.none { it.contains("tap ") })
    }

    @Test
    fun `step limit abort releases held keys`() {
        val config = ExecutorConfig(maxSteps = 1)
        val (transport, _, executor) = fixture(mode = "ble_rel", config = config)
        try {
            executor.tap(1000, 1000)
            fail("步数超限应中止")
        } catch (e: ExecutorAborted) {
            assertTrue(e.message!!.contains("步数"))
        }
        assertTrue(transport.sent.contains("release"))
    }

    @Test
    fun `link failure during action aborts without sending gesture`() {
        val (transport, client, executor) = fixture(mode = "usb_abs")
        client.close()
        try {
            executor.tap(10, 10)
            fail("链路断开应中止")
        } catch (_: ExecutorAborted) {
        }
        assertTrue(transport.sent.none { it.contains("tap ") })
    }

    @Test
    fun `screen geometry change recalculates relative targets and forces re-home`() {
        var screen = 1080 to 2400
        val (transport, _, executor) = fixture(
            mode = "ble_rel",
            config = ExecutorConfig(gain = 1.0),
            screenSizeProvider = { screen },
        )
        executor.tap(500, 500)
        assertEquals(1, transport.sent.count { it == "in_mode ble_rel home" })

        // Same geometry: reuses homed position without extra home
        transport.sent.clear()
        executor.tap(500, 500)
        assertEquals(0, transport.sent.count { it == "in_mode ble_rel home" })

        // Rotate screen (landscape): must invalidate relative cursor state, re-home, and move to rotated target
        transport.sent.clear()
        screen = 2400 to 1080
        executor.tap(500, 500)
        assertEquals(1, transport.sent.count { it == "in_mode ble_rel home" })
        val totalDx = transport.sent
            .filter { it.startsWith("in_mode ble_rel move ") }
            .sumOf { it.split(" ")[3].toInt() }
        val totalDy = transport.sent
            .filter { it.startsWith("in_mode ble_rel move ") }
            .sumOf { it.split(" ")[4].toInt() }
        assertEquals(1200, totalDx)
        assertEquals(540, totalDy)
    }

    @Test
    fun `invalid screen size aborts before sending any pointer command`() {
        for (badSize in listOf(0 to 2400, 1080 to 0, -10 to 2400)) {
            val (transport, _, executor) = fixture(
                mode = "ble_rel",
                screenSizeProvider = { badSize },
            )
            try {
                executor.tap(500, 500)
                fail("非法屏幕尺寸 $badSize 应中止")
            } catch (e: ExecutorAborted) {
                assertTrue(e.message?.contains("屏幕尺寸") == true)
            }
            assertTrue(transport.sent.none { it.contains("home") || it.contains("move ") || it.contains("click") })
        }
    }
}
