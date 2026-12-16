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

/** t0148：pinch / double_tap / drag 在 PointerExecutor 三路径上的分派、拒绝与急停语义。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class PinchDragExecutorTest {

    private class FakeTransport(
        var mode: String = "usb_abs",
        var rejectPinch: Boolean = false,
        var rejectDrag: Boolean = false,
    ) : HidTransport {
        var state = LinkState.CONNECTED
        val sent = mutableListOf<String>()

        override fun write(line: String): String {
            if (line.startsWith("hello")) return "ok hello"
            val id = line.substringBefore(' ')
            val command = line.substringAfter(' ')
            sent.add(command)
            return when {
                command == "status" ->
                    """$id ok {"mode":"$mode","usb":"${if (mode == "usb_abs") "ok" else "asleep"}","ble":"${if (mode == "usb_abs") "unavailable" else "ok"}","ble_abs":true,"path_guard":true,"keyboard":false}"""
                rejectPinch && command.contains(" pinch ") -> "$id err unknown command"
                rejectDrag && command.contains(" drag ") -> "$id err unknown command"
                else -> "$id ok"
            }
        }

        override fun state(): LinkState = state

        override fun close() {
            state = LinkState.DISCONNECTED
        }
    }

    private fun fixture(
        mode: String = "usb_abs",
        rejectPinch: Boolean = false,
        rejectDrag: Boolean = false,
        sleeper: (Long) -> Unit = { },
    ): Triple<FakeTransport, BleHidClient, PointerExecutor> {
        val transport = FakeTransport(mode = mode, rejectPinch = rejectPinch, rejectDrag = rejectDrag)
        val client = BleHidClient(transport, maxPending = 8)
        client.connect()
        val executor = PointerExecutor(
            client = client,
            sleeper = sleeper,
            systemBleHidReadyProvider = { true },
        )
        return Triple(transport, client, executor)
    }

    @Test
    fun `pinch sends guarded symmetric spacing on absolute paths`() {
        val (usbTransport, _, usbExecutor) = fixture(mode = "usb_abs")
        usbExecutor.pinch(500, 500, directionIn = true, magnitude = "short")
        assertEquals("in_mode usb_abs pinch 16384 16384 12000 8500 300", usbTransport.sent.last())

        val (bleTransport, _, bleExecutor) = fixture(mode = "ble_abs")
        bleExecutor.pinch(500, 250, directionIn = false, magnitude = "short")
        assertEquals("in_mode ble_abs pinch 16384 8192 7500 10800 300", bleTransport.sent.last())
        bleExecutor.pinch(500, 250, directionIn = false, magnitude = "long")
        assertEquals("in_mode ble_abs pinch 16384 8192 7500 12000 600", bleTransport.sent.last())
    }

    @Test
    fun `pinch geometry meets the 27mm scale threshold after clamp and keeps in shrink out enlarge semantics`() {
        // 1080px 屏下 27mm ≈ 428px；轴单位换算 1080 / 32767 px。
        val thresholdUnits = 428.0 * 32767.0 / 1080.0
        val axisFull = 32_767
        fun clampedSpan(center: Int, half: Int): Pair<Int, Int> {
            val left = (center - half).coerceIn(0, axisFull)
            val right = (center + half).coerceIn(0, axisFull)
            return left to right
        }
        // 覆盖中心点与左右近边缘（含 0/1000 极端中心），按固件 constrain 模拟实际触点。
        listOf(0, 1_000, 3_277, 16_384, 29_490, 31_767, 32_767).forEach { requestedCenter ->
            for (magnitude in listOf("short", "long")) {
                val inGeom = PointerExecutor.geometryForPinch(requestedCenter, directionIn = true, magnitude = magnitude)
                val outGeom = PointerExecutor.geometryForPinch(requestedCenter, directionIn = false, magnitude = magnitude)
                val inStart = clampedSpan(inGeom.centerAxis, inGeom.halfStart)
                val inEnd = clampedSpan(inGeom.centerAxis, inGeom.halfEnd)
                val outStart = clampedSpan(outGeom.centerAxis, outGeom.halfStart)
                val outEnd = clampedSpan(outGeom.centerAxis, outGeom.halfEnd)
                val inStartSpan = inStart.second - inStart.first
                val inEndSpan = inEnd.second - inEnd.first
                val outStartSpan = outStart.second - outStart.first
                val outEndSpan = outEnd.second - outEnd.first
                assertTrue("in 应由宽向窄收拢（$requestedCenter/$magnitude: $inStartSpan -> $inEndSpan）", inStartSpan > inEndSpan)
                assertTrue("out 应由基准向外张开（$requestedCenter/$magnitude: $outStartSpan -> $outEndSpan）", outEndSpan > outStartSpan)
                assertTrue("in 起手有效跨度须越过 27mm 门槛：$inStartSpan", inStartSpan > thresholdUnits)
                assertTrue("in 终点有效跨度须越过 27mm 门槛：$inEndSpan", inEndSpan > thresholdUnits)
                assertTrue("out 起手有效跨度须越过 27mm 门槛：$outStartSpan", outStartSpan > thresholdUnits)
                assertTrue("out 终点有效跨度须越过 27mm 门槛：$outEndSpan", outEndSpan > thresholdUnits)
                assertTrue("in 收拢倍率须明显缩小", inEndSpan.toDouble() / inStartSpan <= 0.80)
                assertTrue("out 张开倍率须明显放大", outEndSpan.toDouble() / outStartSpan >= 1.25)
                // 魅族 20 Android 16 实测 ScaleGestureDetector 起手约消耗 1500 轴单位跨度；
                // 扣除此容差后真机累计倍率仍须满足阈值，避免仅靠几何倍率踩线。
                val spanSlopAxis = 1_500.0
                assertTrue(
                    "in 扣起手容差后仍须缩小：$inEndSpan / ($inStartSpan - $spanSlopAxis)",
                    inEndSpan.toDouble() / (inStartSpan - spanSlopAxis) <= 0.80,
                )
                assertTrue(
                    "out 扣起手容差后仍须放大：$outEndSpan / ($outStartSpan + $spanSlopAxis)",
                    outEndSpan.toDouble() / (outStartSpan + spanSlopAxis) >= 1.25,
                )
                listOf(inStart, inEnd, outStart, outEnd).forEach { (left, right) ->
                    assertTrue("左触点须离开系统边缘手势热区：$left", left >= PointerExecutor.EDGE_SAFE_MARGIN_AXIS)
                    assertTrue("右触点须离开系统边缘手势热区：$right", right <= axisFull - PointerExecutor.EDGE_SAFE_MARGIN_AXIS)
                }
                assertEquals(if (magnitude == "short") 300 else 600, inGeom.durationMs)
                assertEquals(inGeom.durationMs, outGeom.durationMs)
                assertTrue(inGeom.halfStart in 0..PointerExecutor.MAX_PINCH_HALF)
                assertTrue(inGeom.halfEnd in 0..PointerExecutor.MAX_PINCH_HALF)
                assertTrue(outGeom.halfStart in 0..PointerExecutor.MAX_PINCH_HALF)
                assertTrue(outGeom.halfEnd in 0..PointerExecutor.MAX_PINCH_HALF)
            }
            val inShort = PointerExecutor.geometryForPinch(requestedCenter, true, "short")
            val inLong = PointerExecutor.geometryForPinch(requestedCenter, true, "long")
            val outShort = PointerExecutor.geometryForPinch(requestedCenter, false, "short")
            val outLong = PointerExecutor.geometryForPinch(requestedCenter, false, "long")
            assertTrue("in/long 收拢幅度应大于 in/short", inLong.halfEnd.toDouble() / inLong.halfStart < inShort.halfEnd.toDouble() / inShort.halfStart)
            assertTrue("out/long 放大倍率应大于 out/short", outLong.halfEnd.toDouble() / outLong.halfStart > outShort.halfEnd.toDouble() / outShort.halfStart)
            val outShortEffective = (outShort.halfEnd * 2.0) / (outShort.halfStart * 2.0 + 1_500.0)
            val outLongEffective = (outLong.halfEnd * 2.0) / (outLong.halfStart * 2.0 + 1_500.0)
            assertTrue("out/long 真机有效倍率应明显大于 out/short", outLongEffective > outShortEffective)
        }
    }

    @Test
    fun `pinch on ble_rel is typed unsupported and sends nothing`() {
        val (transport, _, executor) = fixture(mode = "ble_rel")
        try {
            executor.pinch(500, 500, directionIn = true, magnitude = "short")
            fail("ble_rel pinch 应类型化拒绝")
        } catch (expected: ActionUnsupportedException) {
            assertTrue(expected.message!!.contains("ble_rel"))
        }
        assertTrue(transport.sent.none { it.contains("pinch") })
    }

    @Test
    fun `pinch against old firmware unknown command maps to unsupported`() {
        val (_, _, executor) = fixture(mode = "usb_abs", rejectPinch = true)
        try {
            executor.pinch(500, 500, directionIn = false, magnitude = "short")
            fail("旧固件 pinch 应映射为不支持")
        } catch (expected: ActionUnsupportedException) {
            assertTrue(expected.message!!.contains("不支持"))
        }
    }

    @Test
    fun `pinch invalid magnitude is unsupported before any send`() {
        val (transport, _, executor) = fixture(mode = "usb_abs")
        try {
            executor.pinch(500, 500, directionIn = true, magnitude = "huge")
            fail("非法 magnitude 应拒绝")
        } catch (expected: ActionUnsupportedException) {
            assertTrue(expected.message!!.contains("magnitude"))
        }
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun `double tap sends two taps with bounded interval on both paths`() {
        val sleeps = mutableListOf<Long>()
        val (usbTransport, _, usbExecutor) = fixture(mode = "usb_abs", sleeper = { sleeps += it })
        usbExecutor.doubleTap(500, 250, intervalMs = 110)
        assertEquals(
            listOf("in_mode usb_abs tap 16384 8192", "in_mode usb_abs tap 16384 8192"),
            usbTransport.sent.filter { it.contains(" tap ") },
        )
        assertEquals(110L, sleeps.sum())

        val (relTransport, _, relExecutor) = fixture(mode = "ble_rel")
        relExecutor.doubleTap(500, 500, intervalMs = 110)
        assertEquals(2, relTransport.sent.count { it == "in_mode ble_rel click" })
    }

    @Test
    fun `double tap emergency stop during interval aborts second tap`() {
        val sleeps = mutableListOf<Long>()
        lateinit var client: BleHidClient
        var stopped = false
        val (transport, created, executor) = fixture(mode = "usb_abs") { ms ->
            sleeps += ms
            if (!stopped) {
                stopped = true
                client.emergencyStop()
            }
        }
        client = created
        try {
            executor.doubleTap(500, 500, intervalMs = 200)
            fail("间隔内急停应中止第二次点击")
        } catch (expected: ExecutorAborted) {
            assertTrue(expected.message!!.contains("停止"))
        }
        assertEquals(1, transport.sent.count { it.contains(" tap ") })
    }

    @Test
    fun `drag sends single continuous firmware drag on absolute path`() {
        val (transport, _, executor) = fixture(mode = "usb_abs")
        executor.drag(100, 100, 500, 500, holdMs = 450, durationMs = 600)
        assertEquals(
            "in_mode usb_abs drag 3277 3277 16384 16384 450 600",
            transport.sent.last(),
        )
    }

    @Test
    fun `drag on ble_rel presses holds moves and releases exactly once at the end`() {
        val (transport, _, executor) = fixture(mode = "ble_rel")
        executor.drag(100, 100, 500, 500, holdMs = 450, durationMs = 600)
        val pressIndex = transport.sent.indexOf("in_mode ble_rel press")
        val releaseIndex = transport.sent.lastIndexOf("in_mode ble_rel release")
        assertTrue("应先 press 再 release，实际=${transport.sent}", pressIndex >= 0 && releaseIndex > pressIndex)
        assertEquals(1, transport.sent.count { it == "in_mode ble_rel release" })
        val between = transport.sent.subList(pressIndex + 1, releaseIndex)
        assertTrue("press 与 release 之间应为移动帧，实际=$between", between.any { it.startsWith("in_mode ble_rel move ") })
        assertTrue("拖拽中途不得抬指，实际=$between", between.none { it.contains("release") })
    }

    @Test
    fun `drag against old firmware unknown command maps to unsupported`() {
        val (_, _, executor) = fixture(mode = "usb_abs", rejectDrag = true)
        try {
            executor.drag(100, 100, 500, 500, holdMs = 450, durationMs = 600)
            fail("旧固件 drag 应映射为不支持")
        } catch (expected: ActionUnsupportedException) {
            assertTrue(expected.message!!.contains("不支持"))
        }
    }
}
