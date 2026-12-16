package com.obot.app.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class KeyboardlessTextRouterTest {

    private class FakePointer : PointerTapper {
        val events = mutableListOf<String>()
        override fun tap(x: Int, y: Int) {
            events.add("tap:$x,$y")
        }

        override fun longPress(x: Int, y: Int, durationMs: Int) {
            events.add("hold:$x,$y,$durationMs")
        }
    }

    private class FakeNodeWriter(
        private val available: Boolean = true,
        private val succeeds: Boolean = true,
        var anchor: NormalizedPoint? = null,
    ) : NodeTextWriter {
        val written = mutableListOf<String>()
        override fun available(): Boolean = available
        override fun write(text: String): Boolean {
            written.add(text)
            return succeeds
        }

        override fun focusedInputCenter(): NormalizedPoint? = anchor
    }

    private class FakeClipboardWriter(private val succeeds: Boolean = true) : ClipboardWriter {
        val written = mutableListOf<String>()
        override fun writeAndReturnFocus(text: String): Boolean {
            written.add(text)
            return succeeds
        }
        override fun clearSensitiveResidual(): Boolean = true
    }

    private class FakePasteMenuLocator(
        private val responses: MutableList<NormalizedPoint?>,
    ) : PasteMenuLocator {
        var calls = 0
        override fun findPasteButton(): NormalizedPoint? {
            calls++
            return if (responses.isNotEmpty()) responses.removeAt(0) else null
        }
    }

    private class FakeKeypadLocator(
        private val pageMap: Map<Char, NormalizedPoint>? = null,
        private val softMap: Map<Char, NormalizedPoint>? = null,
        private val requireFocusBeforeSoftKeys: Boolean = false,
    ) : KeypadLocator {
        var softKeyboardReady = !requireFocusBeforeSoftKeys

        override fun findPageKeypad(text: String): List<NormalizedPoint>? {
            val map = pageMap ?: return null
            return text.map { map[it] ?: return null }
        }

        override fun findSoftKeyboardKeys(text: String): List<NormalizedPoint>? {
            if (!softKeyboardReady) return null
            val map = softMap ?: return null
            return text.map { map[it] ?: return null }
        }
    }

    private class FakeSubmitLocator(
        private val pageButton: NormalizedPoint? = null,
        private val imeActionKey: NormalizedPoint? = null,
    ) : SubmitActionLocator {
        override fun findPageSubmitButton(): NormalizedPoint? = pageButton
        override fun findSoftKeyboardActionKey(): NormalizedPoint? = imeActionKey
    }

    @Test
    fun `tier 1 direct fill handles ascii, chinese and mixed text without clipboard or pointer`() {
        val pointer = FakePointer()
        val node = FakeNodeWriter(available = true, succeeds = true)
        val clipboard = FakeClipboardWriter()
        val paster = MouseMenuClipboardPaster(
            clipboardWriter = clipboard,
            pointer = pointer,
            pasteMenuLocator = FakePasteMenuLocator(mutableListOf(NormalizedPoint(140, 260))),
            sleeper = { },
        )
        val router = TextInputRouter(
            pointer = pointer,
            nodeWriter = node,
            clipboardPaster = paster,
            sleeper = { },
        )

        assertEquals(InputRoute.NODE_SET_TEXT, router.dispatch("hello 42"))
        assertEquals(InputRoute.NODE_SET_TEXT, router.dispatch("你好，测试"))
        assertEquals(InputRoute.NODE_SET_TEXT, router.dispatch("欧宝 v2.0"))
        assertEquals(listOf("hello 42", "你好，测试", "欧宝 v2.0"), node.written)
        assertTrue("直填成功时不得污染剪贴板", clipboard.written.isEmpty())
        assertTrue("直填成功时不得触发指针操作", pointer.events.isEmpty())
    }

    @Test
    fun `tier 1 focuses target point before writing when switching fields or initially unfocused`() {
        val pointer = FakePointer()
        val clipboard = FakeClipboardWriter()
        var activeField = "fieldA"
        val fieldAnchors = mapOf(
            "fieldA" to NormalizedPoint(500, 115),
            "fieldB" to NormalizedPoint(500, 181),
        )
        val fieldValues = mutableMapOf<String, String>()
        val switchingPointer = object : PointerTapper {
            override fun tap(x: Int, y: Int) {
                pointer.tap(x, y)
                if (x == 500 && y == 181) activeField = "fieldB"
            }

            override fun longPress(x: Int, y: Int, durationMs: Int) {
                pointer.longPress(x, y, durationMs)
            }
        }
        val dynamicWriter = object : NodeTextWriter {
            override fun available(): Boolean = activeField.isNotEmpty()
            override fun write(text: String): Boolean {
                fieldValues[activeField] = text
                return true
            }

            override fun focusedInputCenter(): NormalizedPoint? = fieldAnchors[activeField]
        }
        val router = TextInputRouter(
            pointer = switchingPointer,
            nodeWriter = dynamicWriter,
            clipboardPaster = MouseMenuClipboardPaster(
                clipboardWriter = clipboard,
                pointer = switchingPointer,
                pasteMenuLocator = FakePasteMenuLocator(mutableListOf(NormalizedPoint(140, 260))),
                sleeper = { },
            ),
            sleeper = { },
        )

        assertEquals(
            InputRoute.NODE_SET_TEXT,
            router.dispatch("新备注", TextInputTarget(NormalizedPoint(500, 181))),
        )
        assertEquals(listOf("tap:500,181"), pointer.events)
        assertEquals(mapOf("fieldB" to "新备注"), fieldValues)
        assertTrue("切框直填不得污染剪贴板", clipboard.written.isEmpty())
    }

    @Test
    fun `empty text is a no-op and newline is rejected`() {
        val pointer = FakePointer()
        val router = TextInputRouter(pointer = pointer, sleeper = { })
        assertEquals(InputRoute.EMPTY, router.dispatch(""))
        assertTrue(pointer.events.isEmpty())

        try {
            router.dispatch("line1\nline2")
            fail("换行文本应被拒绝")
        } catch (e: TextInputException) {
            assertTrue(e.message!!.contains("换行"))
        }
    }

    @Test
    fun `tier 2 clipboard paste refreshes input anchor after ime settle and clicks paste menu`() {
        val pointer = FakePointer()
        val clipboard = FakeClipboardWriter(succeeds = true)
        val locator = FakePasteMenuLocator(mutableListOf(null, NormalizedPoint(138, 268)))
        val paster = MouseMenuClipboardPaster(
            clipboardWriter = clipboard,
            pointer = pointer,
            pasteMenuLocator = locator,
            inputAnchorProvider = { NormalizedPoint(500, 320) }, // 软键盘顶起后的最新位置
            sleeper = { },
        )
        val router = TextInputRouter(
            pointer = pointer,
            nodeWriter = null,
            clipboardPaster = paster,
            sleeper = { },
        )

        val route = router.dispatch("你好，WebView！", TextInputTarget(NormalizedPoint(500, 700)))
        assertEquals(InputRoute.MOUSE_PASTE_MENU, route)
        assertEquals(listOf("你好，WebView！"), clipboard.written)
        assertEquals(
            listOf(
                "tap:500,700",
                "hold:500,320,650",
                "tap:138,268",
            ),
            pointer.events,
        )
        assertEquals(2, locator.calls)
    }

    @Test
    fun `tier 2 taps explicit target point before re-reading focused anchor when switching fields`() {
        val pointer = FakePointer()
        val clipboard = FakeClipboardWriter(succeeds = true)
        var focusedAnchor = NormalizedPoint(500, 115) // 上一个输入框仍保持焦点
        val switchingPointer = object : PointerTapper {
            override fun tap(x: Int, y: Int) {
                pointer.tap(x, y)
                if (x == 500 && y == 181) {
                    focusedAnchor = NormalizedPoint(500, 181)
                }
            }

            override fun longPress(x: Int, y: Int, durationMs: Int) {
                pointer.longPress(x, y, durationMs)
            }
        }
        val paster = MouseMenuClipboardPaster(
            clipboardWriter = clipboard,
            pointer = switchingPointer,
            pasteMenuLocator = FakePasteMenuLocator(mutableListOf(NormalizedPoint(140, 260))),
            inputAnchorProvider = { focusedAnchor },
            sleeper = { },
        )
        val router = TextInputRouter(
            pointer = switchingPointer,
            nodeWriter = null,
            clipboardPaster = paster,
            sleeper = { },
        )

        assertEquals(
            InputRoute.MOUSE_PASTE_MENU,
            router.dispatch("Note-2026", TextInputTarget(NormalizedPoint(500, 181))),
        )
        assertEquals(
            listOf("tap:500,181", "hold:500,181,650", "tap:140,260"),
            pointer.events,
        )
    }

    @Test
    fun `tier 2 falls back to explicit target point when focused editable node is absent`() {
        val pointer = FakePointer()
        val clipboard = FakeClipboardWriter(succeeds = true)
        val paster = MouseMenuClipboardPaster(
            clipboardWriter = clipboard,
            pointer = pointer,
            pasteMenuLocator = FakePasteMenuLocator(mutableListOf(NormalizedPoint(138, 268))),
            inputAnchorProvider = { null },
            sleeper = { },
        )
        val router = TextInputRouter(
            pointer = pointer,
            nodeWriter = null,
            clipboardPaster = paster,
            sleeper = { },
        )

        assertEquals(
            InputRoute.MOUSE_PASTE_MENU,
            router.dispatch("你好，网页", TextInputTarget(NormalizedPoint(500, 314))),
        )
        assertEquals(
            listOf("tap:500,314", "hold:500,314,650", "tap:138,268"),
            pointer.events,
        )
    }

    @Test
    fun `fallback from tier 1 to tier 2 does not re-tap stale pre-IME coordinate after focus shift`() {
        val pointer = FakePointer()
        val clipboard = FakeClipboardWriter(succeeds = true)
        var imeShifted = false
        val shiftingPointer = object : PointerTapper {
            override fun tap(x: Int, y: Int) {
                pointer.tap(x, y)
                if (x == 500 && y == 700) {
                    // 首次点击底部输入框后软键盘弹出，输入框上移至 y=320
                    imeShifted = true
                }
            }

            override fun longPress(x: Int, y: Int, durationMs: Int) {
                pointer.longPress(x, y, durationMs)
            }
        }
        val currentAnchor = { if (imeShifted) NormalizedPoint(500, 320) else null }
        val nonDirectFillWriter = object : NodeTextWriter {
            override fun available(): Boolean = false
            override fun write(text: String): Boolean = false
            override fun focusedInputCenter(): NormalizedPoint? = currentAnchor()
        }
        val paster = MouseMenuClipboardPaster(
            clipboardWriter = clipboard,
            pointer = shiftingPointer,
            pasteMenuLocator = FakePasteMenuLocator(mutableListOf(NormalizedPoint(138, 268))),
            inputAnchorProvider = currentAnchor,
            sleeper = { },
        )
        val router = TextInputRouter(
            pointer = shiftingPointer,
            nodeWriter = nonDirectFillWriter,
            clipboardPaster = paster,
            sleeper = { },
        )

        assertEquals(
            InputRoute.MOUSE_PASTE_MENU,
            router.dispatch("你好，底部框", TextInputTarget(NormalizedPoint(500, 700))),
        )
        // 只在初始聚焦时点过一次 (500,700)；软键盘顶起后绝不再重复点击旧坐标 (500,700)，直接长按新坐标 (500,320)
        assertEquals(
            listOf("tap:500,700", "hold:500,320,650", "tap:138,268"),
            pointer.events,
        )
    }

    @Test
    fun `tier 2 short-circuits cleanly on clipboard write failure or missing anchor`() {
        val pointer = FakePointer()
        val failingClipboard = FakeClipboardWriter(succeeds = false)
        val pasterFail = MouseMenuClipboardPaster(
            clipboardWriter = failingClipboard,
            pointer = pointer,
            pasteMenuLocator = FakePasteMenuLocator(mutableListOf(NormalizedPoint(138, 268))),
            inputAnchorProvider = { NormalizedPoint(500, 314) },
            sleeper = { },
        )
        val failResult = pasterFail.paste("你好", TextInputTarget(NormalizedPoint(500, 314)))
        assertTrue(failResult is PasteAttemptResult.NotPasted)
        assertTrue("剪贴板失败时不得执行任何指针点击或长按", pointer.events.isEmpty())

        val untouchedClipboard = FakeClipboardWriter(succeeds = true)
        val pasterNoAnchor = MouseMenuClipboardPaster(
            clipboardWriter = untouchedClipboard,
            pointer = pointer,
            pasteMenuLocator = FakePasteMenuLocator(mutableListOf(NormalizedPoint(138, 268))),
            inputAnchorProvider = { null },
            sleeper = { },
        )
        val noAnchorResult = pasterNoAnchor.paste("你好", TextInputTarget(point = null))
        assertTrue(noAnchorResult is PasteAttemptResult.NotPasted)
        assertTrue("无输入框锚点时不得改写剪贴板", untouchedClipboard.written.isEmpty())
        assertTrue("无输入框锚点时不得执行任何指针动作", pointer.events.isEmpty())
    }

    @Test
    fun `paste channel clears only after menu appears and taps the refreshed button`() {
        val pointer = FakePointer()
        val log = mutableListOf<String>()
        val locator = FakePasteMenuLocator(
            mutableListOf(NormalizedPoint(140, 260), NormalizedPoint(150, 270)),
        )
        val paster = MouseMenuClipboardPaster(
            clipboardWriter = FakeClipboardWriter(),
            pointer = pointer,
            pasteMenuLocator = locator,
            inputAnchorProvider = { NormalizedPoint(500, 320) },
            sleeper = { },
            fieldClearer = {
                log += "clear"
                true
            },
        )

        val result = paster.paste("北京", TextInputTarget(NormalizedPoint(500, 700), clearFirst = true))

        assertTrue(result is PasteAttemptResult.Pasted)
        assertTrue((result as PasteAttemptResult.Pasted).cleared)
        assertEquals(listOf("clear"), log)
        assertEquals(
            "清空后必须按重新定位的粘贴按钮坐标点击",
            listOf("tap:500,700", "hold:500,320,650", "tap:150,270"),
            pointer.events,
        )
    }

    @Test
    fun `paste channel never clears original text when menu is absent`() {
        val pointer = FakePointer()
        var cleared = 0
        val paster = MouseMenuClipboardPaster(
            clipboardWriter = FakeClipboardWriter(),
            pointer = pointer,
            pasteMenuLocator = FakePasteMenuLocator(mutableListOf(null, null)),
            inputAnchorProvider = { NormalizedPoint(500, 320) },
            sleeper = { },
            menuPollAttempts = 2,
            fieldClearer = {
                cleared++
                true
            },
        )

        val result = paster.paste("北京", TextInputTarget(NormalizedPoint(500, 700), clearFirst = true))

        assertTrue(result is PasteAttemptResult.NotPasted)
        assertEquals("粘贴菜单未出现时不得提前清空原内容", 0, cleared)
        assertEquals(listOf("tap:500,700", "hold:500,320,650"), pointer.events)
    }

    @Test
    fun `tier 2 never blind-taps when paste menu is absent and reports diagnostic failure`() {
        val pointer = FakePointer()
        val clipboard = FakeClipboardWriter(succeeds = true)
        val locator = FakePasteMenuLocator(mutableListOf(null, null, null, null, null, null))
        val paster = MouseMenuClipboardPaster(
            clipboardWriter = clipboard,
            pointer = pointer,
            pasteMenuLocator = locator,
            inputAnchorProvider = { NormalizedPoint(500, 314) },
            sleeper = { },
            menuPollAttempts = 3,
        )
        val router = TextInputRouter(
            pointer = pointer,
            nodeWriter = FakeNodeWriter(succeeds = false),
            clipboardPaster = paster,
            sleeper = { },
        )

        try {
            router.dispatch("长篇中文无法粘贴", TextInputTarget(NormalizedPoint(500, 314), ensureFocusTap = false))
            fail("未找到粘贴菜单且无法兜底时应抛出诊断异常")
        } catch (e: TextInputException) {
            assertTrue(e.message!!.contains("粘贴"))
            assertTrue(e.message!!.contains("安全中止"))
        }
        assertEquals(listOf("hold:500,314,650"), pointer.events)
    }

    @Test
    fun `tier 3 taps page built-in numeric keypad in order when direct fill and paste fail`() {
        val pointer = FakePointer()
        val paster = MouseMenuClipboardPaster(
            clipboardWriter = FakeClipboardWriter(succeeds = true),
            pointer = pointer,
            pasteMenuLocator = FakePasteMenuLocator(mutableListOf(null, null)),
            inputAnchorProvider = { null },
            sleeper = { },
            menuPollAttempts = 2,
        )
        val keypad = FakeKeypadLocator(
            pageMap = mapOf(
                '1' to NormalizedPoint(160, 720),
                '2' to NormalizedPoint(500, 720),
                '3' to NormalizedPoint(840, 720),
                '0' to NormalizedPoint(500, 920),
            )
        )
        val router = TextInputRouter(
            pointer = pointer,
            nodeWriter = FakeNodeWriter(available = false),
            clipboardPaster = paster,
            keypadLocator = keypad,
            sleeper = { },
        )

        assertEquals(InputRoute.PAGE_KEYPAD_TAP, router.dispatch("1230"))
        assertEquals(
            listOf("tap:160,720", "tap:500,720", "tap:840,720", "tap:500,920"),
            pointer.events,
        )
    }

    @Test
    fun `tier 4 taps soft keyboard keys for short ascii text after waking keyboard`() {
        val pointer = FakePointer()
        val keypad = FakeKeypadLocator(
            softMap = mapOf(
                'a' to NormalizedPoint(110, 780),
                'b' to NormalizedPoint(540, 860),
                '1' to NormalizedPoint(80, 700),
            ),
            requireFocusBeforeSoftKeys = true,
        )
        val wakingPointer = object : PointerTapper {
            override fun tap(x: Int, y: Int) {
                pointer.tap(x, y)
                if (x == 480 && y == 300) keypad.softKeyboardReady = true
            }

            override fun longPress(x: Int, y: Int, durationMs: Int) {
                pointer.longPress(x, y, durationMs)
            }
        }
        val router = TextInputRouter(
            pointer = wakingPointer,
            nodeWriter = null,
            clipboardPaster = object : ClipboardPaster {
                override fun paste(text: String, target: TextInputTarget): PasteAttemptResult =
                    PasteAttemptResult.NotPasted("未出现粘贴菜单")
            },
            keypadLocator = keypad,
            sleeper = { },
        )

        val route = router.dispatch("ab1", TextInputTarget(NormalizedPoint(480, 300)))
        assertEquals(InputRoute.SOFT_KEYBOARD_TAP, route)
        assertEquals(
            listOf("tap:480,300", "tap:110,780", "tap:540,860", "tap:80,700"),
            pointer.events,
        )
    }

    @Test
    fun `over-length non-direct-fill text aborts safely without tapping soft keyboard`() {
        val pointer = FakePointer()
        val keypad = FakeKeypadLocator(
            softMap = ('a'..'z').associateWith { NormalizedPoint(200, 800) }
        )
        val router = TextInputRouter(
            pointer = pointer,
            nodeWriter = null,
            clipboardPaster = object : ClipboardPaster {
                override fun paste(text: String, target: TextInputTarget): PasteAttemptResult =
                    PasteAttemptResult.NotPasted("无粘贴菜单")
            },
            keypadLocator = keypad,
            maxSoftKeyboardLength = 12,
            sleeper = { },
        )

        try {
            router.dispatch("abcdefghijklmnop", TextInputTarget(NormalizedPoint(400, 300)))
            fail("超长文本应安全中止")
        } catch (e: TextInputException) {
            assertTrue(e.message!!.contains("超长"))
            assertTrue(e.message!!.contains("手动输入"))
        }
        assertTrue("超长中止不得点击软键盘", pointer.events.isEmpty())
    }

    @Test
    fun `submit prefers page submit button and falls back to soft keyboard action key`() {
        val pointer = FakePointer()
        val routerWithPageBtn = TextInputRouter(
            pointer = pointer,
            submitLocator = FakeSubmitLocator(
                pageButton = NormalizedPoint(500, 420),
                imeActionKey = NormalizedPoint(910, 920),
            ),
        )
        assertEquals(SubmitRoute.PAGE_SUBMIT_BUTTON, routerWithPageBtn.submit())
        assertEquals(listOf("tap:500,420"), pointer.events)

        pointer.events.clear()
        val routerWithImeKey = TextInputRouter(
            pointer = pointer,
            submitLocator = FakeSubmitLocator(
                pageButton = null,
                imeActionKey = NormalizedPoint(910, 920),
            ),
        )
        assertEquals(SubmitRoute.SOFT_KEYBOARD_ACTION_KEY, routerWithImeKey.submit())
        assertEquals(listOf("tap:910,920"), pointer.events)

        pointer.events.clear()
        val routerWithNone = TextInputRouter(
            pointer = pointer,
            submitLocator = FakeSubmitLocator(null, null),
        )
        try {
            routerWithNone.submit()
            fail("无提交入口时应拒绝盲点")
        } catch (e: TextInputException) {
            assertTrue(e.message!!.contains("盲点"))
        }
        assertTrue(pointer.events.isEmpty())
    }
}
