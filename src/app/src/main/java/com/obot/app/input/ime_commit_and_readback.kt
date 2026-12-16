package com.obot.app.input

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo

/** 文字输入增强选项：支持清空重填与确认上屏后顺手提交。 */
data class TextInputOptions(
    val clearFirst: Boolean = false,
    val submit: Boolean = false,
)

/** 目标可编辑输入框状态快照；密码框强制 `text = null` 以杜绝任何明文回读。 */
data class InputFieldSnapshot(
    val exists: Boolean,
    val text: String?,
    val isPassword: Boolean,
    val focused: Boolean = true,
    val hintText: String? = null,
)

/** 输入框前检、清空与写后即时刷新回读接口。 */
interface NodeFieldInspector {
    fun inspectTargetField(targetPoint: NormalizedPoint? = null): InputFieldSnapshot?
    fun refreshAndReadback(targetPoint: NormalizedPoint? = null): InputFieldSnapshot?
    fun clearFocusedField(): Boolean
}

/** Android 13+ (API 33) 无障碍输入法会话连接最小适配接缝，便于离线单测完整验证回退链。 */
interface ImeInputConnectionAdapter {
    fun finishComposingText(): Boolean
    fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean
    fun commitText(text: CharSequence, newCursorPosition: Int): Boolean
}

/** 输入法整段直交结果：区分失败、成功提交与成功替换清空，供诚实回执使用。 */
enum class ImeCommitOutcome {
    FAILED,
    COMMITTED,
    COMMITTED_WITH_CLEAR,
}

/** 第 1.5 级中间通道：在 `ACTION_SET_TEXT` 不可用且进入剪贴板长按粘贴前，通过系统输入法整段直交文本。 */
interface ImeTextCommitter {
    fun isSupported(): Boolean
    fun commitWholeText(text: String, clearFirst: Boolean = false): ImeCommitOutcome
}

/**
 * 基于 API 33+ `AccessibilityService.InputMethod` 的整段直交实现：
 * - 不注册任何实体键盘、不切换系统默认输入法；
 * - 在 API < 33、ROM 未暴露 `InputMethod` 或目标无活跃输入连接时平滑返回 `false`，交由剪贴板粘贴菜单降级。
 */
class AccessibilityImeTextCommitter(
    private val serviceProvider: () -> AccessibilityService? = { null },
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val connectionProvider: (() -> ImeInputConnectionAdapter?)? = null,
) : ImeTextCommitter {

    override fun isSupported(): Boolean {
        if (sdkIntProvider() < Build.VERSION_CODES.TIRAMISU) return false
        return resolveConnection() != null
    }

    override fun commitWholeText(text: String, clearFirst: Boolean): ImeCommitOutcome {
        if (sdkIntProvider() < Build.VERSION_CODES.TIRAMISU) return ImeCommitOutcome.FAILED
        val conn = resolveConnection() ?: return ImeCommitOutcome.FAILED
        return runCatching {
            conn.finishComposingText()
            val cleared = if (clearFirst) {
                conn.deleteSurroundingText(MAX_CLEAR_CHARS, MAX_CLEAR_CHARS)
            } else {
                false
            }
            if (!conn.commitText(text, 1)) return@runCatching ImeCommitOutcome.FAILED
            when {
                clearFirst && cleared -> ImeCommitOutcome.COMMITTED_WITH_CLEAR
                else -> ImeCommitOutcome.COMMITTED
            }
        }.getOrDefault(ImeCommitOutcome.FAILED)
    }

    private fun resolveConnection(): ImeInputConnectionAdapter? {
        connectionProvider?.let { return it.invoke() }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val service = serviceProvider() ?: return null
        return Api33ImeBridge.wrap(service)
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private object Api33ImeBridge {
        fun wrap(service: AccessibilityService): ImeInputConnectionAdapter? {
            val ic = runCatching { service.inputMethod?.currentInputConnection }.getOrNull() ?: return null
            return object : ImeInputConnectionAdapter {
                override fun finishComposingText(): Boolean = runCatching {
                    ic.commitText("", 1, null)
                    true
                }.getOrDefault(false)

                override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean = runCatching {
                    ic.deleteSurroundingText(beforeLength, afterLength)
                    true
                }.getOrDefault(false)

                override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean = runCatching {
                    ic.commitText(text, newCursorPosition, null)
                    true
                }.getOrDefault(false)
            }
        }
    }

    companion object {
        private const val MAX_CLEAR_CHARS = 4_096
    }
}

/** 基于 `AccessibilityService` 实时刷新目标输入框并执行回读（密码框严格拒绝明文回读）。 */
class AccessibilityNodeFieldInspector(
    private val serviceProvider: () -> AccessibilityService?,
    private val passwordFieldsAllowed: () -> Boolean = { false },
) : NodeFieldInspector {

    override fun inspectTargetField(targetPoint: NormalizedPoint?): InputFieldSnapshot? =
        readFocusedEditable(refreshFirst = false)

    override fun refreshAndReadback(targetPoint: NormalizedPoint?): InputFieldSnapshot? =
        readFocusedEditable(refreshFirst = true)

    override fun clearFocusedField(): Boolean {
        val node = findFocusedEditableNode() ?: return false
        return try {
            if (node.isPassword && !passwordFieldsAllowed()) return false
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } finally {
            node.safeRecycle()
        }
    }

    private fun readFocusedEditable(refreshFirst: Boolean): InputFieldSnapshot? {
        val node = findFocusedEditableNode() ?: return null
        return try {
            if (refreshFirst) {
                runCatching { node.refresh() }
            }
            val isPwd = node.isPassword
            val hint = node.hintText?.toString()?.takeIf { it.isNotEmpty() }
            val actualText = if (isPwd && !passwordFieldsAllowed()) {
                null
            } else {
                extractCommittedEditableText(node, hint)
            }
            InputFieldSnapshot(
                exists = true,
                text = actualText,
                isPassword = isPwd,
                focused = node.isFocused,
                hintText = hint,
            )
        } finally {
            node.safeRecycle()
        }
    }

    private fun extractCommittedEditableText(node: AccessibilityNodeInfo, hint: String?): String {
        if (node.isShowingHintText) return ""
        val raw = node.text?.toString().orEmpty()
        if (raw.isEmpty()) return ""
        if (hint != null && raw == hint) return ""
        return raw
    }

    private fun findFocusedEditableNode(): AccessibilityNodeInfo? {
        val service = serviceProvider() ?: return null
        return findFocusedEditableInputNode(service)
    }
}

/** 文字输入诚实回执：记录实际生效通道、回读校验是否匹配、非密码框当前文本摘要及顺手提交结果。 */
data class TextInputReceipt(
    val route: InputRoute,
    val verified: Boolean,
    val readbackPreview: String? = null,
    val submitted: Boolean = false,
    val submitRoute: SubmitRoute? = null,
    val clearedFirst: Boolean = false,
    val diagnosticNote: String = "",
    /** 无任何可读编辑节点（纯自绘/画布框）：通道成功执行但无法回读，不禁止用户后续手动提交。 */
    val unobservable: Boolean = false,
    /** 密码框掩码回读仅确认非空、未核验内容：与 verified 的明文核验严格区分的三态回执。 */
    val maskedUnverified: Boolean = false,
) {
    /** 已核验上屏、无节点但通道成功执行，或密码框掩码确认非空（既有放行语义）。 */
    fun countsAsCommitted(): Boolean = verified || unobservable || maskedUnverified

    fun formatHonestSummary(requestedText: String): String = buildString {
        append("通道=").append(routeLabel(route))
        if (clearedFirst) append("，已先清空原内容")
        when {
            verified -> append("，回读一致")
            maskedUnverified -> append("，掩码仅确认非空、未核验内容")
            unobservable -> append("，无可读节点未核验")
            else -> append("，回读不一致")
        }
        if (readbackPreview != null) {
            val preview = readbackPreview.replace('\n', ' ').take(MAX_PREVIEW_CHARS)
            append("（当前框内文本：「").append(preview).append("」）")
        }
        if (diagnosticNote.isNotBlank()) {
            // 诊断告警（含剪贴板残留清空失败）不被预览遮蔽（t0113）。
            append("（").append(diagnosticNote).append("）")
        } else if (readbackPreview == null) {
            val wanted = requestedText.take(20)
            append("（目标文本：「").append(wanted).append("」）")
        }
        if (submitted && submitRoute != null) {
            append("，已触发提交(").append(submitRoute.name.lowercase()).append(")")
        } else if (diagnosticNote.contains("未触发提交")) {
            append("，因回读未确认已跳过盲提交")
        }
    }

    companion object {
        private const val MAX_PREVIEW_CHARS = 32

        fun routeLabel(route: InputRoute): String = when (route) {
            InputRoute.EMPTY -> "空文本跳过(EMPTY)"
            InputRoute.NODE_SET_TEXT -> "无障碍直填(NODE_SET_TEXT)"
            InputRoute.IME_COMMIT_TEXT -> "输入法整段直交(IME_COMMIT_TEXT)"
            InputRoute.MOUSE_PASTE_MENU -> "剪贴板粘贴菜单(MOUSE_PASTE_MENU)"
            InputRoute.PAGE_KEYPAD_TAP -> "页面数字盘(PAGE_KEYPAD_TAP)"
            InputRoute.SOFT_KEYBOARD_TAP -> "短文本软键盘(SOFT_KEYBOARD_TAP)"
        }
    }
}
