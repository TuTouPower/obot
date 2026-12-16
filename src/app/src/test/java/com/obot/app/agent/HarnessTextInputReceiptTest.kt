package com.obot.app.agent

import com.obot.app.input.AccessibilityImeTextCommitter
import com.obot.app.input.ClipboardWriter
import com.obot.app.input.ImeCommitOutcome
import com.obot.app.input.ImeInputConnectionAdapter
import com.obot.app.input.InputFieldSnapshot
import com.obot.app.input.InputRoute
import com.obot.app.input.KeypadLocator
import com.obot.app.input.MouseMenuClipboardPaster
import com.obot.app.input.NodeFieldInspector
import com.obot.app.input.NodeTextWriter
import com.obot.app.input.NormalizedPoint
import com.obot.app.input.PasteMenuLocator
import com.obot.app.input.PointerTapper
import com.obot.app.input.SubmitActionLocator
import com.obot.app.input.SubmitRoute
import com.obot.app.input.TextInputException
import com.obot.app.input.TextInputOptions
import com.obot.app.input.TextInputRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HarnessTextInputReceiptTest {

    @Test
    fun `ime commit reports clear separately so receipts stay honest when deletion fails`() {
        val conn = object : ImeInputConnectionAdapter {
            override fun finishComposingText(): Boolean = true
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean = false
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean = true
        }
        val committer = AccessibilityImeTextCommitter(
            sdkIntProvider = { 33 },
            connectionProvider = { conn },
        )

        assertEquals(ImeCommitOutcome.COMMITTED, committer.commitWholeText("北京", clearFirst = true))
    }

    @Test
    fun `AC-002 text input supports clear_first, submit, password protection, IME intermediate commit fallback chain, and honest readback receipt`() {
        val pointerEvents = mutableListOf<String>()
        val pointer = object : PointerTapper {
            override fun tap(x: Int, y: Int) {
                pointerEvents += "tap:$x,$y"
            }

            override fun longPress(x: Int, y: Int, durationMs: Int) {
                pointerEvents += "hold:$x,$y,$durationMs"
            }
        }

        var fieldBuffer = "旧备注"
        var isPasswordField = false
        var setTextAllowed = true
        var imeSupported = true
        var imeCommitResult = true
        var pasteAvailable = true
        var dropWriteSilently = false

        val inspector = object : NodeFieldInspector {
            override fun inspectTargetField(targetPoint: NormalizedPoint?): InputFieldSnapshot =
                InputFieldSnapshot(
                    exists = true,
                    text = if (isPasswordField) null else fieldBuffer,
                    isPassword = isPasswordField,
                    focused = true,
                )

            override fun refreshAndReadback(targetPoint: NormalizedPoint?): InputFieldSnapshot =
                InputFieldSnapshot(
                    exists = true,
                    text = if (isPasswordField) null else fieldBuffer,
                    isPassword = isPasswordField,
                    focused = true,
                )

            override fun clearFocusedField(): Boolean {
                if (isPasswordField) return false
                fieldBuffer = ""
                return true
            }
        }

        val nodeWriter = object : NodeTextWriter {
            override fun available(): Boolean = setTextAllowed
            override fun write(text: String): Boolean {
                if (!setTextAllowed) return false
                if (!dropWriteSilently) {
                    fieldBuffer = text
                }
                return true
            }

            override fun focusedInputCenter(): NormalizedPoint = NormalizedPoint(500, 300)
        }

        val fakeImeConn = object : ImeInputConnectionAdapter {
            override fun finishComposingText(): Boolean = true
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                fieldBuffer = ""
                return true
            }

            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                if (!imeCommitResult) return false
                if (!dropWriteSilently) {
                    fieldBuffer += text.toString()
                }
                return true
            }
        }
        val imeCommitter = AccessibilityImeTextCommitter(
            sdkIntProvider = { if (imeSupported) 33 else 32 },
            connectionProvider = { if (imeSupported) fakeImeConn else null },
        )

        val clipboard = object : ClipboardWriter {
            override fun writeAndReturnFocus(text: String): Boolean = pasteAvailable
            override fun clearSensitiveResidual(): Boolean = true
        }
        val paster = MouseMenuClipboardPaster(
            clipboardWriter = clipboard,
            pointer = object : PointerTapper {
                override fun tap(x: Int, y: Int) {
                    pointer.tap(x, y)
                    if (x == 220 && y == 260 && !dropWriteSilently) {
                        fieldBuffer += "粘贴文本"
                    }
                }

                override fun longPress(x: Int, y: Int, durationMs: Int) = pointer.longPress(x, y, durationMs)
            },
            pasteMenuLocator = object : PasteMenuLocator {
                override fun findPasteButton(): NormalizedPoint? =
                    if (pasteAvailable) NormalizedPoint(220, 260) else null
            },
            inputAnchorProvider = { NormalizedPoint(500, 300) },
            sleeper = { },
        )
        val keypadLocator = object : KeypadLocator {
            override fun findPageKeypad(text: String): List<NormalizedPoint>? = null
            override fun findSoftKeyboardKeys(text: String): List<NormalizedPoint>? =
                text.map { ch ->
                    pointer.let { NormalizedPoint(100 + (ch.code % 10) * 40, 820) }
                }
        }
        val submitLocator = object : SubmitActionLocator {
            override fun findPageSubmitButton(): NormalizedPoint = NormalizedPoint(880, 300)
            override fun findSoftKeyboardActionKey(): NormalizedPoint? = null
        }

        val router = TextInputRouter(
            pointer = object : PointerTapper {
                override fun tap(x: Int, y: Int) {
                    pointer.tap(x, y)
                    if (y == 820 && !dropWriteSilently) {
                        fieldBuffer += "7"
                    }
                }

                override fun longPress(x: Int, y: Int, durationMs: Int) = pointer.longPress(x, y, durationMs)
            },
            nodeWriter = nodeWriter,
            imeCommitter = imeCommitter,
            clipboardPaster = paster,
            keypadLocator = keypadLocator,
            submitLocator = submitLocator,
            fieldInspector = inspector,
            sleeper = { },
        )

        // 1) Tier 1 直填 + clear_first + submit：清空旧内容、写入新内容、回读一致并自动触发提交点击
        val directReceipt = router.dispatchWithReceipt(
            text = "少冰三分糖",
            options = TextInputOptions(clearFirst = true, submit = true),
        )
        assertEquals(InputRoute.NODE_SET_TEXT, directReceipt.route)
        assertTrue(directReceipt.clearedFirst)
        assertTrue(directReceipt.verified)
        assertEquals("少冰三分糖", directReceipt.readbackPreview)
        assertTrue(directReceipt.submitted)
        assertEquals(SubmitRoute.PAGE_SUBMIT_BUTTON, directReceipt.submitRoute)
        assertTrue(pointerEvents.contains("tap:880,300"))

        // 2) ACTION_SET_TEXT 不可用但支持 API 33+ 输入法整段提交时：优先走 IME_COMMIT_TEXT 中间通道，零剪贴板/零长按
        pointerEvents.clear()
        fieldBuffer = "残留词"
        setTextAllowed = false
        imeSupported = true
        val imeReceipt = router.dispatchWithReceipt(
            text = "美团外卖红包",
            options = TextInputOptions(clearFirst = true, submit = false),
        )
        assertEquals(InputRoute.IME_COMMIT_TEXT, imeReceipt.route)
        assertTrue(imeReceipt.verified)
        assertEquals("美团外卖红包", imeReceipt.readbackPreview)
        assertTrue("输入法整段提交不应触发任何长按粘贴或按键点击", pointerEvents.isEmpty())

        // 3) IME 中间通道不支持时（如 SDK 32）：平滑降级至鼠标粘贴菜单，再降级至短文本软键盘（全程零实体键盘）
        imeSupported = false
        fieldBuffer = ""
        val pasteReceipt = router.dispatchWithReceipt(text = "粘贴文本")
        assertEquals(InputRoute.MOUSE_PASTE_MENU, pasteReceipt.route)
        assertTrue(pasteReceipt.verified)

        pasteAvailable = false
        fieldBuffer = ""
        val softKeyReceipt = router.dispatchWithReceipt(text = "77")
        assertEquals(InputRoute.SOFT_KEYBOARD_TAP, softKeyReceipt.route)
        assertTrue(softKeyReceipt.verified)
        assertEquals("77", softKeyReceipt.readbackPreview)

        // 4) 应用静默丢弃输入导致回读不一致：诚实回报 verified=false，且即便请求 submit=true 也不盲目点击提交
        pointerEvents.clear()
        setTextAllowed = true
        dropWriteSilently = true
        fieldBuffer = ""
        val unlandedReceipt = router.dispatchWithReceipt(
            text = "未上屏文字",
            options = TextInputOptions(clearFirst = false, submit = true),
        )
        // 新三态级联语义下这里表示「最后可读通道」：IME 不支持、粘贴不可用、中文不满足软键盘资格，
        // 因此降级尝试后仍诚实回报 NODE_SET_TEXT 未核验，而非旧语义的「静默丢弃后不降级」。
        assertEquals(InputRoute.NODE_SET_TEXT, unlandedReceipt.route)
        assertFalse("回读未匹配时必须诚实报告 verified=false", unlandedReceipt.verified)
        assertFalse("回读未匹配时严禁盲点提交按钮", unlandedReceipt.submitted)
        assertFalse(pointerEvents.contains("tap:880,300"))
        assertTrue(unlandedReceipt.formatHonestSummary("未上屏文字").contains("回读不一致"))

        // 5) 密码框保护：拒绝追加写入（PASSWORD_FIELD_RESTRICTED），且回读绝不暴露任何密码明文
        dropWriteSilently = false
        fieldBuffer = "MySecretPin888"
        isPasswordField = true
        try {
            router.dispatchWithReceipt(text = "99", options = TextInputOptions(clearFirst = false))
            fail("密码框追加写入必须被拒绝")
        } catch (e: TextInputException) {
            assertEquals(ActionErrorCode.PASSWORD_FIELD_RESTRICTED, e.errorCode)
        }
        val pwdSnap = inspector.refreshAndReadback()
        assertTrue(pwdSnap.isPassword)
        assertNull("密码框回读绝不得返回明文", pwdSnap.text)
    }
}
