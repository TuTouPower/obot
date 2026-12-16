package com.obot.app.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Retired legacy tests:
 * - t047: `parseMode accepts both firmware and bridge mode names` & implicit `ble_abs` inference.
 * - t0118: `parseStatus enforces unified three-path structured JSON contract with all required booleans`
 *   & `parseStatus parses and validates optional ble pairing window fields` (omitted `usb`/`ble` fields)
 *   retired because t0118 splits GATT control link from USB/BLE HID readiness and requires `usb` & `ble`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class HidProtocolTest {

    @Test
    fun `axis maps normalized coordinates and clamps out of range`() {
        assertEquals(0, HidProtocol.axis(0))
        assertEquals(16384, HidProtocol.axis(500))
        assertEquals(32767, HidProtocol.axis(1000))
        assertEquals(0, HidProtocol.axis(-3))
        assertEquals(32767, HidProtocol.axis(1003))
    }

    @Test
    fun `buildRequest prefixes numeric id and rejects oversized or multiline commands`() {
        assertEquals("7 tap 100 200", HidProtocol.buildRequest(7, "tap 100 200"))
        try {
            HidProtocol.buildRequest(1, "type a\nb")
            fail("换行命令应被拒绝")
        } catch (_: HidProtocolException) {
        }
        try {
            HidProtocol.buildRequest(1, "type " + "a".repeat(600))
            fail("超过 512 字节的请求应被拒绝")
        } catch (_: HidProtocolException) {
        }
    }

    @Test
    fun `parseStatus requires usb and ble states and computes hidReady and bleHidReady`() {
        val usb = HidProtocol.parseStatus(
            """{"mode":"usb_abs","usb":"ok","ble":"unavailable","ble_abs":true,"path_guard":true,"keyboard":false}"""
        )
        assertEquals(HidMode.USB_ABS, usb.mode)
        assertEquals("ok", usb.usbState)
        assertEquals("unavailable", usb.bleState)
        assertTrue(usb.bleAbsCapable)
        assertTrue(usb.pathGuard)
        assertFalse(usb.keyboardEnabled)
        assertTrue(usb.hidReady)
        assertFalse(usb.bleHidReady)

        val bleOk = HidProtocol.parseStatus(
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"board_id":"obot-8uNeAugj","board_profile":"generic_4m"}"""
        )
        assertEquals("obot-8uNeAugj", bleOk.boardId)
        assertEquals("", usb.boardId)
        assertEquals("", usb.boardProfile)

        val usbBoard = HidProtocol.parseStatus(
            """{"mode":"usb_abs","usb":"ok","ble":"unavailable","ble_abs":true,"path_guard":true,"keyboard":false,"board_id":"obot-8uNeAugj"}"""
        )
        assertEquals("generic_4m", bleOk.boardProfile)
        assertEquals("obot-8uNeAugj", usbBoard.boardId)
        assertTrue(usbBoard.hidReady)
        assertEquals(HidMode.BLE_ABS, bleOk.mode)
        assertTrue(bleOk.bleAbsCapable)
        assertTrue(bleOk.pathGuard)
        assertFalse(bleOk.keyboardEnabled)
        assertTrue(bleOk.hidReady)
        assertTrue(bleOk.bleHidReady)

        val splitBrain = HidProtocol.parseStatus(
            """{"mode":"ble_rel","usb":"asleep","ble":"unavailable","ble_abs":false,"path_guard":true,"keyboard":true}"""
        )
        assertEquals(HidMode.BLE_REL, splitBrain.mode)
        assertFalse(splitBrain.bleAbsCapable)
        assertTrue(splitBrain.pathGuard)
        assertTrue(splitBrain.keyboardEnabled)
        assertFalse(splitBrain.hidReady)
        assertFalse(splitBrain.bleHidReady)

        val rejected = listOf(
            """{"mode":"ble_abs","ble_abs":true,"path_guard":true,"keyboard":false}""",
            """{"mode":"ble_abs","usb":"asleep","ble_abs":true,"path_guard":true,"keyboard":false}""",
            """{"mode":"ble_abs","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false}""",
            """{"mode":"ble_abs","usb":"bad","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false}""",
            """{"mode":"ble_abs","usb":"asleep","ble":"ready","ble_abs":true,"path_guard":true,"keyboard":false}""",
            """{"mode":"abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false}""",
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","path_guard":true,"keyboard":false}""",
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"keyboard":false}""",
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true}""",
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":"true","path_guard":true,"keyboard":false}""",
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":"true","keyboard":false}""",
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":"false"}""",
            """{"mode":"rel","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false}""",
            "not json",
        )
        for (raw in rejected) {
            try {
                HidProtocol.parseStatus(raw)
                fail("缺少或非法的 status 载荷应被拒绝: $raw")
            } catch (_: HidProtocolException) {
            }
        }
    }

    @Test
    fun `parseStatus validates optional ble pairing window fields under full usb and ble contract`() {
        val status = HidProtocol.parseStatus(
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"ble_paired":false,"pairing_window_open":true,"pairing_window_remaining_sec":120}"""
        )
        assertEquals(false, status.blePaired)
        assertEquals(true, status.pairingWindowOpen)
        assertEquals(120, status.pairingWindowRemainingSec)

        val omitted = HidProtocol.parseStatus(
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false}"""
        )
        assertNull(omitted.blePaired)
        assertNull(omitted.pairingWindowOpen)
        assertNull(omitted.pairingWindowRemainingSec)

        for (bad in listOf(
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"ble_paired":"true"}""",
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"pairing_window_open":1}""",
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"pairing_window_remaining_sec":-1}""",
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"pairing_window_remaining_sec":true}""",
        )) {
            try {
                HidProtocol.parseStatus(bad)
                fail("非法配对状态字段应被拒绝: $bad")
            } catch (_: HidProtocolException) {
            }
        }
    }

    @Test
    fun `parseWakeList uses structured JSON and supports empty catalog or escaped strings`() {
        val parsed = HidProtocol.parseWakeList("""{"active":"nihao \"xiaozhi\"","words":["nihao \"xiaozhi\"","sophia"]}""")
        assertEquals("nihao \"xiaozhi\"", parsed.active)
        assertEquals(listOf("nihao \"xiaozhi\"", "sophia"), parsed.words)
        val empty = HidProtocol.parseWakeList("""{"active":"","words":[]}""")
        assertNull(empty.active)
        assertTrue(empty.words.isEmpty())

        for (bad in listOf("not json", """{"active":"","words":"bad"}""", """{"active":"","words":[123]}""")) {
            try {
                HidProtocol.parseWakeList(bad)
                fail("非法 wake_list 载荷应被拒绝: $bad")
            } catch (_: HidProtocolException) {
            }
        }
    }

    @Test
    fun `replyPayload separates ok err and unrelated lines`() {
        assertEquals("ok", HidProtocol.replyPayload("3 ok", 3))
        assertEquals("""{"mode":"rel"}""", HidProtocol.replyPayload("""3 ok {"mode":"rel"}""", 3))
        assertNull(HidProtocol.replyPayload("2 ok", 3))
        try {
            HidProtocol.replyPayload("3 err unknown command", 3)
            fail("err 回复应抛异常")
        } catch (_: HidProtocolException) {
        }
        assertTrue(HidProtocol.isReplyFor("3 ok", 3))
    }


    @Test
    fun `parseStatus parses optional mic capability and rejects illegal values`() {
        val ready = HidProtocol.parseStatus(
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"mic":"ready"}"""
        )
        assertEquals(HidMicState.READY, ready.micState)
        val absent = HidProtocol.parseStatus(
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"mic":"absent"}"""
        )
        assertEquals(HidMicState.ABSENT, absent.micState)
        val legacy = HidProtocol.parseStatus(
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false}"""
        )
        assertEquals(HidMicState.UNKNOWN, legacy.micState)
        for (bad in listOf(
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"mic":1}""",
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"mic":"online"}""",
        )) {
            try {
                HidProtocol.parseStatus(bad)
                fail("非法 mic 字段应被拒绝: $bad")
            } catch (_: HidProtocolException) {
            }
        }
    }

    @Test
    fun `parseStatus treats transport as an optional strictly validated field`() {
        val wired = HidProtocol.parseStatus(
            """{"mode":"usb_abs","transport":"usb_cdc","usb":"ok","ble":"unavailable","ble_abs":true,"path_guard":true,"keyboard":false}"""
        )
        assertEquals(ControlTransport.USB_CDC, wired.transport)
        val wireless = HidProtocol.parseStatus(
            """{"mode":"ble_abs","transport":"ble_gatt","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false}"""
        )
        assertEquals(ControlTransport.BLE_GATT, wireless.transport)
        val idle = HidProtocol.parseStatus(
            """{"mode":"usb_abs","transport":"none","usb":"ok","ble":"unavailable","ble_abs":true,"path_guard":true,"keyboard":false}"""
        )
        assertEquals(ControlTransport.NONE, idle.transport)
        val legacy = HidProtocol.parseStatus(
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false}"""
        )
        assertNull(legacy.transport)
        for (bad in listOf(
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"transport":1}""",
            """{"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false,"transport":"wifi_tcp"}""",
        )) {
            try {
                HidProtocol.parseStatus(bad)
                fail("非法 transport 字段应被拒绝: $bad")
            } catch (_: HidProtocolException) {
            }
        }
    }

    @Test
    fun `parseControlEvent dispatches board button events and ignores status payloads`() {
        assertEquals(
            PeripheralControlEvent.BUTTON_MIC_REQUEST,
            HidProtocol.parseControlEvent("""{"event":"button_mic"}"""),
        )
        assertEquals(
            PeripheralControlEvent.BUTTON_STOP,
            HidProtocol.parseControlEvent("""{"event":"button_stop"}"""),
        )
        assertNull(HidProtocol.parseControlEvent("""{"mode":"ble_abs"}"""))
        assertNull(HidProtocol.parseControlEvent("not json"))
        assertNull(HidProtocol.parseControlEvent("""{"event":"unknown"}"""))
    }

    @Test
    fun `parseStatus rejects non-string board_id`() {
        org.junit.Assert.assertThrows(HidProtocolException::class.java) {
            HidProtocol.parseStatus(
                """{"mode":"usb_abs","usb":"ok","ble":"unavailable","ble_abs":true,"path_guard":true,"keyboard":false,"board_id":42}"""
            )
        }
    }

}
