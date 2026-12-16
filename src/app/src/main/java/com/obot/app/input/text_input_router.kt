package com.obot.app.input

import com.obot.app.agent.ActionErrorCode
import com.obot.app.executor.PointerExecutor

class TextInputException(
    message: String,
    val errorCode: ActionErrorCode = ActionErrorCode.TEXT_INPUT_FAILED,
) : Exception(message)

/** 0..1000 归一化屏幕坐标。 */
data class NormalizedPoint(val x: Int, val y: Int) {
    init {
        require(x in 0..1000 && y in 0..1000) {
            "归一化坐标超出 0..1000 范围: ($x, $y)"
        }
    }
}

/** 目标输入框定位线索；优先在软键盘稳定后重读无障碍聚焦框坐标，避免坐标上移偏差。 */
data class TextInputTarget(
    val point: NormalizedPoint? = null,
    val ensureFocusTap: Boolean = true,
    /** 粘贴/按键级联通道需在真正输入前替换旧内容时置真。 */
    val clearFirst: Boolean = false,
)

/** 免实体键盘多级输入路由结果（含 API 33+ 输入法整段提交中间通道）。 */
enum class InputRoute {
    EMPTY,
    NODE_SET_TEXT,
    IME_COMMIT_TEXT,
    MOUSE_PASTE_MENU,
    PAGE_KEYPAD_TAP,
    SOFT_KEYBOARD_TAP,
}

/** 无实体回车键时的提交/确认动作路由结果。 */
enum class SubmitRoute {
    PAGE_SUBMIT_BUTTON,
    SOFT_KEYBOARD_ACTION_KEY,
}

/** 纯鼠标/指针执行接缝，不包含任何外设键盘打字或组合键指令。 */
interface PointerTapper {
    fun tap(x: Int, y: Int)
    fun longPress(x: Int, y: Int, durationMs: Int = DEFAULT_LONG_PRESS_MS)

    companion object {
        const val DEFAULT_LONG_PRESS_MS = 650
    }
}

/** 将双模/纯鼠标 PointerExecutor 适配为纯指针点击接口。 */
class PointerExecutorTapper(
    private val executor: PointerExecutor,
) : PointerTapper {
    override fun tap(x: Int, y: Int) = executor.tap(x, y)
    override fun longPress(x: Int, y: Int, durationMs: Int) = executor.longPress(x, y, durationMs)
}

/** 第 1 级：无障碍节点直填。 */
interface NodeTextWriter {
    fun available(): Boolean
    fun write(text: String): Boolean
    fun focusedInputCenter(): NormalizedPoint? = null
}

/** 写入系统剪贴板并交还焦点至原前台应用。 */
interface ClipboardWriter {
    fun writeAndReturnFocus(text: String): Boolean

    /** 清空本次粘贴写入的剪贴板残留并复核为空；默认 false，未知实现不冒称已清空。 */
    fun clearSensitiveResidual(): Boolean = false
}

/** 定位长按唤出的系统/网页「粘贴」气泡或输入法剪贴板入口。 */
interface PasteMenuLocator {
    fun findPasteButton(): NormalizedPoint?
}

/** 第 2 级剪贴板 + 鼠标粘贴菜单执行结果；`cleared` 表示实际执行过替换清空，`residualCleared` 表示粘贴残留已清空复核。 */
sealed class PasteAttemptResult {
    data class Pasted(val cleared: Boolean = false, val residualCleared: Boolean = true) : PasteAttemptResult()
    data class NotPasted(val reason: String) : PasteAttemptResult()
}

interface ClipboardPaster {
    fun paste(text: String, target: TextInputTarget = TextInputTarget()): PasteAttemptResult
}

/**
 * 第 2 级实现：先确认存在有效输入框锚点 → 写剪贴板并交还焦点 → 聚焦等待软键盘稳定后重读输入框最新坐标 →
 * 驱动外设长按唤出上下文菜单 → 轮询定位「粘贴」按钮并点击；未定位到时绝不盲点。
 */
class MouseMenuClipboardPaster(
    private val clipboardWriter: ClipboardWriter,
    private val pointer: PointerTapper,
    private val pasteMenuLocator: PasteMenuLocator,
    private val inputAnchorProvider: () -> NormalizedPoint? = { null },
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val postFocusSettleMs: Long = 450L,
    private val imeSettleMs: Long = 400L,
    private val longPressMs: Int = PointerTapper.DEFAULT_LONG_PRESS_MS,
    private val menuPollAttempts: Int = 6,
    private val menuPollIntervalMs: Long = 150L,
    private val fieldClearer: (() -> Boolean)? = null,
) : ClipboardPaster {
    override fun paste(text: String, target: TextInputTarget): PasteAttemptResult {
        val preCheckAnchor = target.point ?: inputAnchorProvider()
            ?: return PasteAttemptResult.NotPasted("无法定位目标输入框坐标")

        if (!clipboardWriter.writeAndReturnFocus(text)) {
            // false 可能是已落盘未复核而非未写入（t0113 f0004）：同样尝试清残留并拼告警。
            val residualCleared = runCatching { clipboardWriter.clearSensitiveResidual() }.getOrDefault(false)
            return PasteAttemptResult.NotPasted(
                "系统剪贴板写入或焦点交还失败" +
                    if (residualCleared) "" else "；剪贴板残留清空失败",
            )
        }
        val attempt = try {
            run {
                if (postFocusSettleMs > 0) sleeper(postFocusSettleMs)

                if (target.ensureFocusTap) {
                    pointer.tap(preCheckAnchor.x, preCheckAnchor.y)
                    if (imeSettleMs > 0) sleeper(imeSettleMs)
                }

                val freshAnchor = inputAnchorProvider() ?: target.point
                if (freshAnchor == null) {
                    PasteAttemptResult.NotPasted("无法定位目标输入框坐标")
                } else {
                    pointer.longPress(freshAnchor.x, freshAnchor.y, longPressMs)
                    pollAndTapPasteMenu(target.clearFirst)
                }
            }
        } catch (error: Exception) {
            // 写入后异常出口（急停中止等）同样先清残留再上抛，不留敏感文本（t0113）。
            runCatching { clipboardWriter.clearSensitiveResidual() }
            throw error
        }
        // 写入已发生即清残留（t0113）：粘贴成功或未命中菜单都不得把敏感文本留在系统剪贴板。
        val residualCleared = runCatching { clipboardWriter.clearSensitiveResidual() }.getOrDefault(false)
        return when (attempt) {
            is PasteAttemptResult.Pasted -> attempt.copy(residualCleared = residualCleared)
            is PasteAttemptResult.NotPasted ->
                if (residualCleared) attempt
                else attempt.copy(reason = attempt.reason + "；剪贴板残留清空失败")
        }
    }

    private fun pollAndTapPasteMenu(clearFirst: Boolean): PasteAttemptResult {
        repeat(menuPollAttempts.coerceAtLeast(1)) {
            if (menuPollIntervalMs > 0) sleeper(menuPollIntervalMs)
            val button = pasteMenuLocator.findPasteButton()
            if (button != null) {
                // 确认粘贴菜单已出现后才清空原内容，避免未命中时提前破坏旧值。
                val cleared = if (clearFirst) fieldClearer?.invoke() == true else false
                val freshButton = if (cleared) {
                    // 清空替换文本可能令气泡收起或位移，必须按清空后坐标重定位，禁止复用旧坐标盲点。
                    pasteMenuLocator.findPasteButton()
                        ?: return PasteAttemptResult.NotPasted("清空原内容后「粘贴」菜单已消失")
                } else {
                    button
                }
                pointer.tap(freshButton.x, freshButton.y)
                return PasteAttemptResult.Pasted(cleared = cleared)
            }
        }
        return PasteAttemptResult.NotPasted("长按后未定位到「粘贴」菜单入口")
    }
}

/** 第 3 级页面自带数字盘与第 4 级短文本屏幕软键盘按键定位器。 */
interface KeypadLocator {
    fun findPageKeypad(text: String): List<NormalizedPoint>?
    fun findSoftKeyboardKeys(text: String): List<NormalizedPoint>?
}

/** 提交/确认动作定位器：优先页面按钮，其次屏幕软键盘右下角动作键。 */
interface SubmitActionLocator {
    fun findPageSubmitButton(): NormalizedPoint?
    fun findSoftKeyboardActionKey(): NormalizedPoint?
}

/**
 * 免实体键盘多级文字输入路由器（`t058` 升级版）：
 * 1. 优先无障碍 `ACTION_SET_TEXT` 直填；
 * 1.5. 直填不可用时，在支持的系统（API 33+）上优先经系统输入法整段直交中间通道（`IME_COMMIT_TEXT`）提交；
 * 2. 再次剪贴板写入 + 交还焦点 + 外设长按唤出「粘贴」菜单并点击；
 * 3. 再次识别页面自带数字/自定义按键面板由鼠标依次点击；
 * 4. 最后仅对短英文/数字/常用符号点击屏幕软键盘兜底；
 * 每次输入完成后立刻刷新回读输入框并返回诚实回执（实际通道 + 回读匹配 + 非密码框当前文本摘要）；
 * 密码框严格拒绝明文回读与追加写入；全链路零实体键盘指令。
 */
class TextInputRouter(
    private val pointer: PointerTapper? = null,
    private val nodeWriter: NodeTextWriter? = null,
    private val imeCommitter: ImeTextCommitter? = null,
    private val clipboardPaster: ClipboardPaster? = null,
    private val keypadLocator: KeypadLocator? = null,
    private val submitLocator: SubmitActionLocator? = null,
    private val fieldInspector: NodeFieldInspector? = null,
    private val maxSoftKeyboardLength: Int = DEFAULT_MAX_SOFT_KEYBOARD_LENGTH,
    private val keyTapIntervalMs: Long = 80L,
    private val focusSettleMs: Long = 200L,
    private val softKeyboardSettleMs: Long = 350L,
    private val passwordFieldsAllowed: () -> Boolean = { false },
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
) {
    fun dispatch(text: String, target: TextInputTarget = TextInputTarget()): InputRoute =
        dispatchWithReceipt(text, target, TextInputOptions()).route

    fun dispatchWithReceipt(
        text: String,
        target: TextInputTarget = TextInputTarget(),
        options: TextInputOptions = TextInputOptions(),
    ): TextInputReceipt {
        if (text.contains('\n') || text.contains('\r')) {
            throw TextInputException("输入文本不支持换行符")
        }
        if (text.isEmpty() && !options.clearFirst) {
            return TextInputReceipt(route = InputRoute.EMPTY, verified = true)
        }

        val focusedTarget = ensureTargetFocused(target)
        val preField = fieldInspector?.inspectTargetField(focusedTarget.point)
        // `clear_first` 不是风险拦截的写入豁免：拦截开启时任何非空文本都不得写入密码框。
        if (preField?.isPassword == true && !passwordFieldsAllowed() && text.isNotEmpty()) {
            throw TextInputException(
                "目标输入框为密码框，风险拦截开启时拒绝写入、清空与明文回读，请交由本人手动输入",
                errorCode = ActionErrorCode.PASSWORD_FIELD_RESTRICTED,
            )
        }

        if (text.isEmpty()) {
            val cleared = if (options.clearFirst) fieldInspector?.clearFocusedField() ?: false else false
            val postClear = fieldInspector?.refreshAndReadback(focusedTarget.point)
            val emptyVerified = postClear == null || (!postClear.isPassword && postClear.text.isNullOrEmpty())
            return TextInputReceipt(
                route = InputRoute.EMPTY,
                verified = emptyVerified,
                readbackPreview = postClear?.takeIf { !it.isPassword }?.text,
                clearedFirst = cleared,
            )
        }

        // clear_first 不再在级联前盲发清空：由各通道自身的覆盖/清空能力协同处理，
        // 上级通道静默失败时不至于先破坏原内容又锁死空框。
        val cascade = executeRouteCascade(
            text = text,
            focusedTarget = focusedTarget,
            clearFirst = options.clearFirst,
        )

        var didSubmit = false
        var submitRoute: SubmitRoute? = null
        var finalNote = cascade.note
        if (options.submit) {
            if (cascade.verified || cascade.maskedUnverified) {
                submitRoute = submit()
                didSubmit = true
            } else {
                val skipReason = if (cascade.unobservable) {
                    "无可读节点未核验上屏，未触发提交"
                } else {
                    "回读未匹配目标文本，未触发提交"
                }
                finalNote = listOf(finalNote, skipReason)
                    .filter { it.isNotBlank() }
                    .joinToString("；")
            }
        }

        return TextInputReceipt(
            route = cascade.route,
            verified = cascade.verified,
            readbackPreview = cascade.preview,
            submitted = didSubmit,
            submitRoute = submitRoute,
            clearedFirst = cascade.clearedFirst,
            diagnosticNote = finalNote,
            unobservable = cascade.unobservable,
            maskedUnverified = cascade.maskedUnverified,
        )
    }

    /** 无实体回车键时的提交/确认：优先点击页面按钮，其次点击屏幕软键盘右下角动作键，绝不盲点。 */
    fun submit(): SubmitRoute {
        val activePointer = pointer
            ?: throw TextInputException("未配置纯鼠标指针执行器，无法执行提交点击")
        val locator = submitLocator
            ?: throw TextInputException("未配置提交动作定位器，拒绝盲点")

        locator.findPageSubmitButton()?.let { button ->
            activePointer.tap(button.x, button.y)
            return SubmitRoute.PAGE_SUBMIT_BUTTON
        }
        locator.findSoftKeyboardActionKey()?.let { actionKey ->
            activePointer.tap(actionKey.x, actionKey.y)
            return SubmitRoute.SOFT_KEYBOARD_ACTION_KEY
        }
        throw TextInputException("未定位到页面提交按钮或屏幕软键盘右下角动作键，拒绝盲点")
    }

    private fun ensureTargetFocused(target: TextInputTarget): TextInputTarget {
        if (nodeWriter == null && imeCommitter == null && fieldInspector == null) return target
        val targetPoint = target.point ?: return target
        val activePointer = pointer ?: return target
        val writer = nodeWriter
        if (!target.ensureFocusTap) return target
        if (writer != null && isAlreadyFocusedAt(writer, targetPoint)) {
            return target.copy(point = writer.focusedInputCenter() ?: targetPoint, ensureFocusTap = false)
        }

        activePointer.tap(targetPoint.x, targetPoint.y)
        if (writer == null) {
            if (focusSettleMs > 0) sleeper(focusSettleMs)
            return target.copy(ensureFocusTap = false)
        }

        // 点击伪搜索框/WebView 输入区后真实可编辑节点可能延迟挂载：有界短轮询等待聚焦节点就绪。
        // 轮询间隔为 0 时不做无界忙等，仅检查一次当前状态。
        if (focusSettleMs <= 0L) {
            val refreshedPoint = writer.focusedInputCenter() ?: targetPoint
            return target.copy(point = refreshedPoint, ensureFocusTap = false)
        }
        val interval = focusSettleMs.coerceAtMost(MAX_FOCUS_POLL_MS)
        var waited = 0L
        while (waited < MAX_FOCUS_POLL_MS) {
            val step = interval.coerceAtMost(MAX_FOCUS_POLL_MS - waited)
            sleeper(step)
            waited += step
            val refreshedPoint = writer.focusedInputCenter()
            if (refreshedPoint != null) return target.copy(point = refreshedPoint, ensureFocusTap = false)
        }
        return target.copy(ensureFocusTap = false)
    }

    private sealed class RouteReadback {
        data class Matched(val preview: String?) : RouteReadback()
        data class Mismatch(val preview: String?, val note: String) : RouteReadback()
        data class Unobservable(val note: String) : RouteReadback()

        /** 密码框掩码非空：只能确认框内有内容，无法核验是否为本次写入（旧值残留时同样成立）。 */
        object MaskedNonEmpty : RouteReadback()
    }

    private data class CascadeResult(
        val route: InputRoute,
        val verified: Boolean,
        val preview: String?,
        val note: String = "",
        val unobservable: Boolean = false,
        val clearedFirst: Boolean = false,
        val maskedUnverified: Boolean = false,
    )

    private data class TapChannelAttempt(
        val executed: Boolean = false,
        val cleared: Boolean = false,
    )

    /**
     * 三态写后回读驱动的多级输入级联：
     * - 核验匹配：立即结束并允许提交；
     * - 可读但不匹配：自动继续向下一级通道降级重试；
     * - 无节点不可观测：在当前无错通道立即停止，避免重复灌入，但诚实返回未核验且禁止盲交。
     */
    private fun executeRouteCascade(
        text: String,
        focusedTarget: TextInputTarget,
        clearFirst: Boolean,
    ): CascadeResult {
        var lastReadableRoute: InputRoute? = null
        var lastPreview: String? = null
        var lastMismatchNote = ""
        var clearConfirmed = false
        var pasteResidualNote = ""
        val failures = mutableListOf<String>()

        fun combinedNote(primary: String): String =
            listOf(primary, pasteResidualNote).filter { it.isNotBlank() }.distinct().joinToString("；")

        fun settle(route: InputRoute): CascadeResult? {
            return when (val outcome = evaluateReadback(text, clearFirst, focusedTarget)) {
                is RouteReadback.Matched -> CascadeResult(
                    route = route,
                    verified = true,
                    preview = outcome.preview,
                    note = combinedNote(""),
                    clearedFirst = clearConfirmed,
                )
                is RouteReadback.Unobservable -> CascadeResult(
                    route = route,
                    verified = false,
                    preview = null,
                    note = combinedNote(outcome.note),
                    unobservable = true,
                    clearedFirst = clearConfirmed,
                )
                RouteReadback.MaskedNonEmpty -> CascadeResult(
                    route = route,
                    verified = false,
                    preview = null,
                    note = combinedNote("掩码仅确认非空、未核验内容"),
                    clearedFirst = clearConfirmed,
                    maskedUnverified = true,
                )
                is RouteReadback.Mismatch -> {
                    lastReadableRoute = route
                    lastPreview = outcome.preview
                    lastMismatchNote = outcome.note
                    failures += "${TextInputReceipt.routeLabel(route)}：${outcome.note}"
                    null
                }
            }
        }

        val writer = nodeWriter
        if (writer != null && writer.available()) {
            if (writer.write(text)) {
                // ACTION_SET_TEXT 本身即整段替换，旧内容不会残留。
                clearConfirmed = clearFirst
                settle(InputRoute.NODE_SET_TEXT)?.let { return it }
            } else {
                failures += "无障碍直填执行失败"
            }
        }

        val ime = imeCommitter
        if (ime != null && ime.isSupported()) {
            when (ime.commitWholeText(text, clearFirst = clearFirst)) {
                ImeCommitOutcome.FAILED -> Unit
                ImeCommitOutcome.COMMITTED_WITH_CLEAR -> {
                    clearConfirmed = true
                    settle(InputRoute.IME_COMMIT_TEXT)?.let { return it }
                }
                ImeCommitOutcome.COMMITTED -> {
                    clearConfirmed = false
                    settle(InputRoute.IME_COMMIT_TEXT)?.let { return it }
                }
            }
        }

        val activePaster = clipboardPaster
        if (activePaster != null) {
            when (val paste = activePaster.paste(text, focusedTarget.copy(clearFirst = clearFirst))) {
                is PasteAttemptResult.Pasted -> {
                    clearConfirmed = paste.cleared
                    if (!paste.residualCleared) {
                        pasteResidualNote = "剪贴板残留清空失败，请本人检查剪贴板"
                        failures += pasteResidualNote
                    }
                    settle(InputRoute.MOUSE_PASTE_MENU)?.let { return it }
                }
                is PasteAttemptResult.NotPasted -> {
                    failures += "粘贴失败（${paste.reason}）"
                    if (paste.reason.contains("剪贴板残留清空失败")) {
                        pasteResidualNote = "剪贴板残留清空失败，请本人检查剪贴板"
                    }
                }
            }
        } else {
            failures += "未配置鼠标粘贴菜单路径"
        }

        val pageKeypad = tryPageKeypad(text, clearFirst)
        if (pageKeypad.executed) {
            clearConfirmed = pageKeypad.cleared
            settle(InputRoute.PAGE_KEYPAD_TAP)?.let { return it }
        }

        if (!isShortSoftKeyboardEligible(text)) {
            failures += "超长或含非短文本字符（长度=${text.length}，上限=$maxSoftKeyboardLength）"
        } else {
            val softKeyboard = trySoftKeyboard(text, focusedTarget, clearFirst)
            if (softKeyboard.executed) {
                clearConfirmed = softKeyboard.cleared
                settle(InputRoute.SOFT_KEYBOARD_TAP)?.let { return it }
            } else {
                failures += "未定位到页面数字盘或屏幕软键盘按键"
            }
        }

        lastReadableRoute?.let { route ->
            return CascadeResult(
                route = route,
                verified = false,
                preview = lastPreview,
                note = combinedNote(
                    lastMismatchNote.takeIf { it.isNotBlank() }
                        ?: "所有输入通道均未确认上屏：${failures.joinToString("；")}",
                ),
                clearedFirst = clearConfirmed,
            )
        }

        throw TextInputException(
            "免键盘文字输入失败：${failures.joinToString("；").ifBlank { "无可用输入通道" }}，已安全中止，请用户手动输入",
        )
    }

    private fun evaluateReadback(
        requestedText: String,
        clearFirst: Boolean,
        target: TextInputTarget,
    ): RouteReadback {
        val postField = fieldInspector?.refreshAndReadback(target.point)
            ?: return RouteReadback.Unobservable("输入已执行，但当前无可读输入框节点回读，未核验上屏")
        if (postField.isPassword && !passwordFieldsAllowed()) {
            return RouteReadback.Unobservable("密码框已禁止明文回读，未核验上屏")
        }
        if (postField.isPassword && passwordFieldsAllowed()) {
            val masked = postField.text.orEmpty()
            return when {
                requestedText.isEmpty() && masked.isEmpty() -> RouteReadback.Matched(null)
                requestedText.isNotEmpty() && masked.isNotEmpty() -> RouteReadback.MaskedNonEmpty
                else -> RouteReadback.Mismatch(
                    preview = null,
                    note = "密码框回读为空，未确认写入",
                )
            }
        }
        val actual = postField.text.orEmpty()
        val normWanted = requestedText.replace(Regex("\\s+"), "")
        val normActual = actual.replace(Regex("\\s+"), "")
        val matched = when {
            normWanted.isEmpty() -> true
            clearFirst -> actual == requestedText || normActual.equals(normWanted, ignoreCase = true)
            else -> actual == requestedText || actual.contains(requestedText) || normActual.contains(normWanted, ignoreCase = true)
        }
        return if (matched) {
            RouteReadback.Matched(actual)
        } else {
            RouteReadback.Mismatch(
                preview = actual,
                note = "期望包含「${requestedText.take(20)}」，实际框内为「${actual.take(24)}」",
            )
        }
    }

    private fun isAlreadyFocusedAt(writer: NodeTextWriter, targetPoint: NormalizedPoint): Boolean {
        val current = writer.focusedInputCenter() ?: return false
        return kotlin.math.abs(current.x - targetPoint.x) <= FOCUS_MATCH_TOLERANCE &&
            kotlin.math.abs(current.y - targetPoint.y) <= FOCUS_MATCH_TOLERANCE
    }

    private fun tryPageKeypad(text: String, clearFirst: Boolean): TapChannelAttempt {
        val activePointer = pointer ?: return TapChannelAttempt()
        val locator = keypadLocator ?: return TapChannelAttempt()
        val pageKeys = locator.findPageKeypad(text) ?: return TapChannelAttempt()
        if (pageKeys.size != text.length) return TapChannelAttempt()
        val cleared = clearFirst && fieldInspector?.clearFocusedField() == true
        tapSequence(activePointer, pageKeys)
        return TapChannelAttempt(executed = true, cleared = cleared)
    }

    private fun trySoftKeyboard(text: String, target: TextInputTarget, clearFirst: Boolean): TapChannelAttempt {
        val activePointer = pointer ?: return TapChannelAttempt()
        val locator = keypadLocator ?: return TapChannelAttempt()
        var softKeys = locator.findSoftKeyboardKeys(text)
        if (softKeys == null) {
            val wakeAnchor = nodeWriter?.focusedInputCenter() ?: target.point
            if (wakeAnchor != null) {
                activePointer.tap(wakeAnchor.x, wakeAnchor.y)
                if (softKeyboardSettleMs > 0) sleeper(softKeyboardSettleMs)
                softKeys = locator.findSoftKeyboardKeys(text)
            }
        }
        if (softKeys == null || softKeys.size != text.length) return TapChannelAttempt()
        val cleared = clearFirst && fieldInspector?.clearFocusedField() == true
        tapSequence(activePointer, softKeys)
        return TapChannelAttempt(executed = true, cleared = cleared)
    }

    private fun isShortSoftKeyboardEligible(text: String): Boolean =
        text.length <= maxSoftKeyboardLength && text.all { ch -> ch.code in 32..126 }

    private fun tapSequence(activePointer: PointerTapper, points: List<NormalizedPoint>) {
        points.forEachIndexed { index, point ->
            if (index > 0 && keyTapIntervalMs > 0) sleeper(keyTapIntervalMs)
            activePointer.tap(point.x, point.y)
        }
    }

    companion object {
        const val DEFAULT_MAX_SOFT_KEYBOARD_LENGTH = 24
        private const val FOCUS_MATCH_TOLERANCE = 25
        private const val MAX_FOCUS_POLL_MS = 600L
    }
}
