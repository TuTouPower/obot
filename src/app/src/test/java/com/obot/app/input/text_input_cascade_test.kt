package com.obot.app.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextInputCascadeTest {
    @Test
    fun `false positive direct set falls through and original text survives until replacement`() {
        var field = "原有站点"
        val visits = mutableListOf<String>()
        val router = TextInputRouter(
            nodeWriter = object : NodeTextWriter {
                override fun available() = true
                override fun write(text: String): Boolean {
                    visits += "node:$field"
                    return true
                }
            },
            imeCommitter = object : ImeTextCommitter {
                override fun isSupported() = true
                override fun commitWholeText(text: String, clearFirst: Boolean): ImeCommitOutcome {
                    visits += "ime:$field:$clearFirst"
                    if (clearFirst) field = text
                    return if (clearFirst) ImeCommitOutcome.COMMITTED_WITH_CLEAR else ImeCommitOutcome.COMMITTED
                }
            },
            fieldInspector = inspector({ field }) { field = "" },
        )

        val receipt = router.dispatchWithReceipt("北京", options = TextInputOptions(clearFirst = true))

        assertEquals(listOf("node:原有站点", "ime:原有站点:true"), visits)
        assertEquals(InputRoute.IME_COMMIT_TEXT, receipt.route)
        assertTrue(receipt.verified)
        assertEquals("北京", receipt.readbackPreview)
    }

    @Test
    fun `unobservable successful route neither repeats input nor blindly submits`() {
        val visits = mutableListOf<String>()
        val router = TextInputRouter(
            nodeWriter = object : NodeTextWriter {
                override fun available() = true
                override fun write(text: String): Boolean {
                    visits += text
                    return true
                }
            },
            clipboardPaster = object : ClipboardPaster {
                override fun paste(text: String, target: TextInputTarget): PasteAttemptResult {
                    visits += "paste:$text"
                    return PasteAttemptResult.Pasted()
                }
            },
            fieldInspector = inspector({ null }) {},
        )

        val receipt = router.dispatchWithReceipt("北京", options = TextInputOptions(submit = true))

        assertEquals(listOf("北京"), visits)
        assertFalse(receipt.verified)
        assertFalse(receipt.submitted)
        assertTrue(receipt.unobservable)
        assertTrue("无节点画布仍需按通道成功回执计为已执行", receipt.countsAsCommitted())
        assertTrue(receipt.diagnosticNote.contains("无可读"))
    }

    @Test
    fun `a tapped search field can attach on a later focus poll`() {
        var elapsed = 0L
        val touches = mutableListOf<NormalizedPoint>()
        var field = ""
        val target = NormalizedPoint(500, 260)
        val readyAt = 150L
        val router = TextInputRouter(
            pointer = object : PointerTapper {
                override fun tap(x: Int, y: Int) { touches += NormalizedPoint(x, y) }
                override fun longPress(x: Int, y: Int, durationMs: Int) = error("意外长按")
            },
            nodeWriter = object : NodeTextWriter {
                override fun available() = elapsed >= readyAt
                override fun focusedInputCenter() = if (available()) target else null
                override fun write(text: String): Boolean {
                    if (!available()) return false
                    field = text
                    return true
                }
            },
            fieldInspector = inspector({ if (elapsed >= readyAt) field else null }) { field = "" },
            focusSettleMs = 50,
            sleeper = { elapsed += it },
        )

        val receipt = router.dispatchWithReceipt("北京", TextInputTarget(target))

        assertEquals(listOf(target), touches)
        assertEquals("检出可编辑节点后必须立即提前返回", readyAt, elapsed)
        assertEquals(InputRoute.NODE_SET_TEXT, receipt.route)
        assertTrue(receipt.verified)
    }

    @Test
    fun `ime false positive falls through to paste`() {
        var field = "旧值"
        val visits = mutableListOf<String>()
        val router = TextInputRouter(
            nodeWriter = object : NodeTextWriter {
                override fun available() = false
                override fun write(text: String) = false
            },
            imeCommitter = object : ImeTextCommitter {
                override fun isSupported() = true
                override fun commitWholeText(text: String, clearFirst: Boolean): ImeCommitOutcome {
                    visits += "ime"
                    return ImeCommitOutcome.COMMITTED
                }
            },
            clipboardPaster = object : ClipboardPaster {
                override fun paste(text: String, target: TextInputTarget): PasteAttemptResult {
                    visits += "paste"
                    field = text
                    return PasteAttemptResult.Pasted()
                }
            },
            fieldInspector = inspector({ field }) { field = "" },
        )

        val receipt = router.dispatchWithReceipt("北京")

        assertEquals(listOf("ime", "paste"), visits)
        assertEquals(InputRoute.MOUSE_PASTE_MENU, receipt.route)
        assertTrue(receipt.verified)
        assertEquals("北京", receipt.readbackPreview)
    }

    @Test
    fun `paste false positive falls through to page keypad`() {
        var field = "旧值"
        val visits = mutableListOf<String>()
        val router = TextInputRouter(
            pointer = object : PointerTapper {
                override fun tap(x: Int, y: Int) {
                    visits += "tap:$x"
                    field += if (x == 100) "1" else "2"
                }
                override fun longPress(x: Int, y: Int, durationMs: Int) = Unit
            },
            clipboardPaster = object : ClipboardPaster {
                override fun paste(text: String, target: TextInputTarget): PasteAttemptResult {
                    visits += "paste"
                    return PasteAttemptResult.Pasted()
                }
            },
            keypadLocator = object : KeypadLocator {
                override fun findPageKeypad(text: String) =
                    listOf(NormalizedPoint(100, 700), NormalizedPoint(200, 700))
                override fun findSoftKeyboardKeys(text: String): List<NormalizedPoint>? = null
            },
            fieldInspector = inspector({ field }) {
                visits += "clear"
                field = ""
            },
        )

        val receipt = router.dispatchWithReceipt("12", options = TextInputOptions(clearFirst = true))

        assertEquals(listOf("paste", "clear", "tap:100", "tap:200"), visits)
        assertEquals(InputRoute.PAGE_KEYPAD_TAP, receipt.route)
        assertTrue(receipt.verified)
    }

    @Test
    fun `focus poll stops at the bounded deadline when no editable node appears`() {
        var elapsed = 0L
        val touches = mutableListOf<NormalizedPoint>()
        val router = TextInputRouter(
            pointer = object : PointerTapper {
                override fun tap(x: Int, y: Int) { touches += NormalizedPoint(x, y) }
                override fun longPress(x: Int, y: Int, durationMs: Int) = Unit
            },
            nodeWriter = object : NodeTextWriter {
                override fun available() = false
                override fun write(text: String) = false
                override fun focusedInputCenter(): NormalizedPoint? = null
            },
            focusSettleMs = 50,
            sleeper = { elapsed += it },
        )

        try {
            router.dispatchWithReceipt("北京", TextInputTarget(NormalizedPoint(500, 260)))
        } catch (_: TextInputException) {
            // 所有输入通道不可用属预期
        }

        assertEquals("短轮询总预算必须有界", 600L, elapsed)
        assertEquals(listOf(NormalizedPoint(500, 260)), touches)
    }

    @Test
    fun `keypad fallback clears old text only right before tapping keys`() {
        var field = "旧值"
        val log = mutableListOf<String>()
        val router = TextInputRouter(
            pointer = object : PointerTapper {
                override fun tap(x: Int, y: Int) {
                    log += "tap:$x,$y"
                    field += if (x == 100) "1" else "2"
                }
                override fun longPress(x: Int, y: Int, durationMs: Int) = Unit
            },
            keypadLocator = object : KeypadLocator {
                override fun findPageKeypad(text: String) =
                    listOf(NormalizedPoint(100, 700), NormalizedPoint(200, 700))
                override fun findSoftKeyboardKeys(text: String): List<NormalizedPoint>? = null
            },
            fieldInspector = inspector({ field }) {
                log += "clear"
                field = ""
            },
        )

        val receipt = router.dispatchWithReceipt("12", options = TextInputOptions(clearFirst = true))

        assertEquals(InputRoute.PAGE_KEYPAD_TAP, receipt.route)
        assertTrue(receipt.verified)
        assertTrue(receipt.clearedFirst)
        assertEquals(listOf("clear", "tap:100,700", "tap:200,700"), log)
    }

    private fun inspector(read: () -> String?, clear: () -> Unit): NodeFieldInspector = object : NodeFieldInspector {
        override fun inspectTargetField(targetPoint: NormalizedPoint?) = read()?.let { InputFieldSnapshot(true, it, false) }
        override fun refreshAndReadback(targetPoint: NormalizedPoint?) = inspectTargetField(targetPoint)
        override fun clearFocusedField(): Boolean {
            clear()
            return true
        }
    }
}
