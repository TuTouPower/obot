package com.obot.app.input

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.PersistableBundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

private const val PASTE_TIMEOUT_MS = 3_000L
private const val FALLBACK_COMMIT_DELAY_MS = 150L
private const val MAX_CLIPBOARD_TEXT_CHARS = 100_000
private const val MIN_PAGE_KEYPAD_DISTINCT_DIGITS = 6
private const val MIN_IME_WIDTH_PX = 200
private const val MIN_IME_HEIGHT_PX = 150

private val PRIMARY_PASTE_LABELS = setOf("粘贴", "paste")
private val IME_PASTE_LABELS = setOf("粘贴", "paste", "粘贴剪贴板")
private val SPACE_KEY_LABELS = setOf("空格", "space")
private val SUBMIT_BUTTON_LABELS = setOf(
    "搜索", "发送", "提交", "提交表单", "提交网页表单", "确认", "确定", "完成", "前往",
    "search", "send", "submit", "done", "go",
)
private val IME_ACTION_LABELS = setOf(
    "搜索", "发送", "完成", "前往", "确认", "下一步", "换行",
    "search", "send", "done", "go", "next", "enter",
)

/** 窗口与节点纯数据快照，便于 JVM / Robolectric 单测覆盖真实筛选逻辑。 */
internal data class NodeSnapshot(
    val label: String,
    val bounds: Rect,
    val clickable: Boolean,
    val enabled: Boolean = true,
    val editable: Boolean = false,
    val focused: Boolean = false,
)

internal data class WindowSnapshot(
    val type: Int,
    val isActive: Boolean,
    val bounds: Rect,
    val nodes: List<NodeSnapshot>,
)

internal fun clampVisibleBounds(
    bounds: Rect,
    screenWidth: Int,
    screenHeight: Int,
): Rect? {
    if (screenWidth <= 0 || screenHeight <= 0 || bounds.isEmpty) return null
    val visibleLeft = bounds.left.coerceIn(0, screenWidth)
    val visibleTop = bounds.top.coerceIn(0, screenHeight)
    val visibleRight = bounds.right.coerceIn(0, screenWidth)
    val visibleBottom = bounds.bottom.coerceIn(0, screenHeight)
    if (visibleRight <= visibleLeft || visibleBottom <= visibleTop) return null
    return Rect(visibleLeft, visibleTop, visibleRight, visibleBottom)
}

internal fun boundsToNormalizedCenter(
    bounds: Rect,
    screenWidth: Int,
    screenHeight: Int,
): NormalizedPoint? {
    val visible = clampVisibleBounds(bounds, screenWidth, screenHeight) ?: return null
    val centerX = (visible.left + visible.right) / 2.0
    val centerY = (visible.top + visible.bottom) / 2.0
    val nx = (centerX / screenWidth * 1000.0).roundToInt().coerceIn(0, 1000)
    val ny = (centerY / screenHeight * 1000.0).roundToInt().coerceIn(0, 1000)
    return NormalizedPoint(nx, ny)
}

internal fun findPasteMenuPoint(
    windows: List<WindowSnapshot>,
    screenWidth: Int,
    screenHeight: Int,
): NormalizedPoint? {
    // 仅在浮窗中定位粘贴入口：1) 非活跃应用浮窗（系统/WebView 粘贴气泡）；2) IME 候选浮窗。
    // 绝不匹配活跃应用正文窗口内的普通文本/按钮或可编辑输入框，避免未弹菜单时盲点无关区域。
    val popupWindows = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && !it.isActive }
    findMatchingClickableNode(popupWindows, PRIMARY_PASTE_LABELS, screenWidth, screenHeight)?.let { return it }

    val imeWindows = windows.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
    return findMatchingClickableNode(imeWindows, IME_PASTE_LABELS, screenWidth, screenHeight)
}

private fun findMatchingClickableNode(
    windows: List<WindowSnapshot>,
    labels: Set<String>,
    screenWidth: Int,
    screenHeight: Int,
): NormalizedPoint? {
    for (window in windows) {
        val match = window.nodes.firstOrNull { node ->
            node.enabled && node.clickable && !node.editable &&
                node.label.trim().lowercase() in labels &&
                boundsToNormalizedCenter(node.bounds, screenWidth, screenHeight) != null
        }
        if (match != null) {
            return boundsToNormalizedCenter(match.bounds, screenWidth, screenHeight)
        }
    }
    return null
}

internal fun findPageKeypadPoints(
    windows: List<WindowSnapshot>,
    text: String,
    screenWidth: Int,
    screenHeight: Int,
): List<NormalizedPoint>? {
    if (text.isEmpty()) return null
    val active = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive }
        ?: return null
    val keyPoints = linkedMapOf<Char, NormalizedPoint>()
    for (node in active.nodes) {
        if (!node.enabled || !node.clickable || node.editable) continue
        val label = node.label.trim()
        if (label.length != 1) continue
        val ch = label[0]
        val center = boundsToNormalizedCenter(node.bounds, screenWidth, screenHeight) ?: continue
        keyPoints.putIfAbsent(ch, center)
    }
    val distinctDigits = keyPoints.keys.count { it in '0'..'9' }
    if (distinctDigits < MIN_PAGE_KEYPAD_DISTINCT_DIGITS) return null
    return text.map { ch -> keyPoints[ch] ?: return null }
}

internal fun findSoftKeyboardKeyPoints(
    windows: List<WindowSnapshot>,
    text: String,
    screenWidth: Int,
    screenHeight: Int,
): List<NormalizedPoint>? {
    if (text.isEmpty()) return null
    val imeWindows = windows.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
    if (imeWindows.isEmpty()) return null
    val exactMap = linkedMapOf<Char, NormalizedPoint>()
    for (window in imeWindows) {
        for (node in window.nodes) {
            if (!node.enabled) continue
            val center = boundsToNormalizedCenter(node.bounds, screenWidth, screenHeight) ?: continue
            val raw = node.label
            val trimmed = raw.trim()
            when {
                raw == " " || trimmed.lowercase() in SPACE_KEY_LABELS -> exactMap.putIfAbsent(' ', center)
                trimmed.length == 1 -> exactMap.putIfAbsent(trimmed[0], center)
            }
        }
    }
    if (exactMap.isEmpty()) return null
    return text.map { ch -> exactMap[ch] ?: return null }
}

internal fun findPageSubmitButtonPoint(
    windows: List<WindowSnapshot>,
    screenWidth: Int,
    screenHeight: Int,
): NormalizedPoint? {
    val active = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive }
        ?: return null
    val match = active.nodes.firstOrNull { node ->
        node.enabled && node.clickable && !node.editable &&
            node.label.trim().lowercase() in SUBMIT_BUTTON_LABELS &&
            boundsToNormalizedCenter(node.bounds, screenWidth, screenHeight) != null
    } ?: return null
    return boundsToNormalizedCenter(match.bounds, screenWidth, screenHeight)
}

internal fun findSoftKeyboardActionKeyPoint(
    windows: List<WindowSnapshot>,
    screenWidth: Int,
    screenHeight: Int,
): NormalizedPoint? {
    val imeWindows = windows.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
    if (imeWindows.isEmpty()) return null

    // 优先使用 IME 窗口暴露的显式动作键节点
    for (window in imeWindows) {
        val explicit = window.nodes.firstOrNull { node ->
            node.enabled && node.label.trim().lowercase() in IME_ACTION_LABELS &&
                boundsToNormalizedCenter(node.bounds, screenWidth, screenHeight) != null
        }
        if (explicit != null) {
            return boundsToNormalizedCenter(explicit.bounds, screenWidth, screenHeight)
        }
    }

    // 自绘软键盘（如搜狗）无独立子节点时，仅在可见 IME 窗口有效矩形内定位右下角动作键
    val visibleIme = imeWindows.firstOrNull { window ->
        !window.bounds.isEmpty &&
            window.bounds.width() >= MIN_IME_WIDTH_PX &&
            window.bounds.height() >= MIN_IME_HEIGHT_PX
    } ?: return null

    val actionX = (visibleIme.bounds.left + visibleIme.bounds.width() * 0.90f).roundToInt()
    val actionY = (visibleIme.bounds.top + visibleIme.bounds.height() * 0.88f).roundToInt()
    return boundsToNormalizedCenter(
        Rect(actionX - 1, actionY - 1, actionX + 1, actionY + 1),
        screenWidth,
        screenHeight,
    )
}

internal fun captureWindowSnapshots(service: AccessibilityService): List<WindowSnapshot> {
    val result = mutableListOf<WindowSnapshot>()
    val windows = service.windows.orEmpty()
    for (window in windows) {
        val windowBounds = Rect()
        window.getBoundsInScreen(windowBounds)
        val root = window.root
        val nodes = mutableListOf<NodeSnapshot>()
        if (root != null) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                val label = node.text?.toString()?.takeIf { it.isNotEmpty() }
                    ?: node.contentDescription?.toString()?.takeIf { it.isNotEmpty() }
                val editable = isEditableInputNode(node)
                if (label != null || editable) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    val clickable = isSelfOrParentClickable(node)
                    nodes.add(
                        NodeSnapshot(
                            label = label.orEmpty(),
                            bounds = rect,
                            clickable = clickable,
                            enabled = node.isEnabled,
                            editable = editable,
                            focused = node.isFocused,
                        )
                    )
                }
                for (index in 0 until node.childCount) {
                    node.getChild(index)?.let(queue::add)
                }
                node.safeRecycle()
            }
        }
        result.add(WindowSnapshot(window.type, window.isActive, windowBounds, nodes))
    }
    return result
}

internal fun isSelfOrParentClickable(node: AccessibilityNodeInfo): Boolean {
    if (node.isClickable) return true
    val parent = node.parent ?: return false
    return try {
        parent.isClickable
    } finally {
        parent.safeRecycle()
    }
}

internal fun isEditableInputNode(node: AccessibilityNodeInfo): Boolean {
    if (node.isEditable) return true
    val className = node.className?.toString().orEmpty()
    return className.endsWith("EditText")
}

/**
 * 定位当前真正可编辑且可操作的输入节点：
 * `findFocus(FOCUS_INPUT)` 在 WebView/自绘容器上可能返回不可编辑的外层容器，此时回退扫描活跃窗口子树中的聚焦 EditText。
 */
internal fun findFocusedEditableInputNode(service: AccessibilityService): AccessibilityNodeInfo? {
    val focused = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
    if (focused != null) {
        if ((isEditableInputNode(focused) || focused.isPassword) && focused.isEnabled) return focused
        focused.safeRecycle()
    }
    for (window in service.windows.orEmpty()) {
        if (!window.isActive) continue
        val root = window.root ?: continue
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if ((isEditableInputNode(node) || node.isPassword) && node.isFocused && node.isEnabled) {
                queue.forEach { it.safeRecycle() }
                return node
            }
            for (index in 0 until node.childCount) {
                node.getChild(index)?.let(queue::add)
            }
            node.safeRecycle()
        }
    }
    return null
}

private fun defaultScreenSize(service: AccessibilityService): Pair<Int, Int> {
    val metrics = service.resources.displayMetrics
    return Pair(metrics.widthPixels, metrics.heightPixels)
}

@Suppress("DEPRECATION")
internal fun AccessibilityNodeInfo.safeRecycle() {
    runCatching { recycle() }
}

/** 第 1 级：直接向已聚焦可编辑节点写完整中英文文本，不声明手势权限、不改写剪贴板。 */
class AccessibilityNodeTextWriter(
    private val serviceProvider: () -> AccessibilityService?,
    private val screenSizeProvider: ((AccessibilityService) -> Pair<Int, Int>)? = null,
) : NodeTextWriter {
    override fun available(): Boolean {
        val node = editableNode() ?: return false
        node.safeRecycle()
        return true
    }

    override fun write(text: String): Boolean {
        val node = editableNode() ?: return false
        val arguments = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text,
            )
        }
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
        } finally {
            node.safeRecycle()
        }
    }

    override fun focusedInputCenter(): NormalizedPoint? {
        val service = serviceProvider() ?: return null
        val (width, height) = screenSizeProvider?.invoke(service) ?: defaultScreenSize(service)
        // 与写入/回读共用同一回退语义：findFocus 命中外层 WebView 容器时扫描活跃窗口内真实聚焦 EditText。
        val focused = findFocusedEditableInputNode(service) ?: return null
        return try {
            val rect = Rect()
            focused.getBoundsInScreen(rect)
            boundsToNormalizedCenter(rect, width, height)
        } finally {
            focused.safeRecycle()
        }
    }

    private fun editableNode(): AccessibilityNodeInfo? {
        val service = serviceProvider() ?: return null
        val node = findFocusedEditableInputNode(service) ?: return null
        val supportsSetText = node.actionList.isEmpty() ||
            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
        if (!node.isEnabled || !supportsSetText) {
            node.safeRecycle()
            return null
        }
        return node
    }
}

/** 第 2 级粘贴菜单定位器：通过无障碍跨窗口树定位「粘贴」气泡。 */
class AccessibilityPasteMenuLocator(
    private val serviceProvider: () -> AccessibilityService?,
    private val screenSizeProvider: ((AccessibilityService) -> Pair<Int, Int>)? = null,
) : PasteMenuLocator {
    override fun findPasteButton(): NormalizedPoint? {
        val service = serviceProvider() ?: return null
        val (width, height) = screenSizeProvider?.invoke(service) ?: defaultScreenSize(service)
        return findPasteMenuPoint(captureWindowSnapshots(service), width, height)
    }
}

/** 第 3/4 级按键定位器：识别页面内建数字盘及屏幕软键盘按键坐标。 */
class AccessibilityKeypadLocator(
    private val serviceProvider: () -> AccessibilityService?,
    private val screenSizeProvider: ((AccessibilityService) -> Pair<Int, Int>)? = null,
) : KeypadLocator {
    override fun findPageKeypad(text: String): List<NormalizedPoint>? {
        val service = serviceProvider() ?: return null
        val (width, height) = screenSizeProvider?.invoke(service) ?: defaultScreenSize(service)
        return findPageKeypadPoints(captureWindowSnapshots(service), text, width, height)
    }

    override fun findSoftKeyboardKeys(text: String): List<NormalizedPoint>? {
        val service = serviceProvider() ?: return null
        val (width, height) = screenSizeProvider?.invoke(service) ?: defaultScreenSize(service)
        return findSoftKeyboardKeyPoints(captureWindowSnapshots(service), text, width, height)
    }
}

/** 提交/确认定位器：优先页面搜索/发送/提交按钮，其次可见软键盘右下角动作键。 */
class AccessibilitySubmitActionLocator(
    private val serviceProvider: () -> AccessibilityService?,
    private val screenSizeProvider: ((AccessibilityService) -> Pair<Int, Int>)? = null,
) : SubmitActionLocator {
    override fun findPageSubmitButton(): NormalizedPoint? {
        val service = serviceProvider() ?: return null
        val (width, height) = screenSizeProvider?.invoke(service) ?: defaultScreenSize(service)
        return findPageSubmitButtonPoint(captureWindowSnapshots(service), width, height)
    }

    override fun findSoftKeyboardActionKey(): NormalizedPoint? {
        val service = serviceProvider() ?: return null
        val (width, height) = screenSizeProvider?.invoke(service) ?: defaultScreenSize(service)
        return findSoftKeyboardActionKeyPoint(captureWindowSnapshots(service), width, height)
    }
}

/** 第 2 级粘贴通道剪贴：API 33+ 附敏感标记防系统浮层外泄（t0113），与开放 API 剪贴板写入同源。 */
internal fun sensitivePlainClip(text: String, label: String = "obot_input"): ClipData {
    val clip = ClipData.newPlainText(label, text)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    return clip
}

/** 可取消的 URI 流读取句柄：取消时关闭已打开输入流，解除阻塞中的 provider 读取。 */
internal class ClipboardUriReadCancellation {
    private val lock = Any()
    private var canceled = false
    private var stream: InputStream? = null

    val isCanceled: Boolean get() = synchronized(lock) { canceled }

    fun register(stream: InputStream) {
        val closeNow = synchronized(lock) {
            if (canceled) {
                true
            } else {
                this.stream = stream
                false
            }
        }
        if (closeNow) runCatching { stream.close() }
    }

    fun cancel() {
        val toClose = synchronized(lock) {
            canceled = true
            stream.also { stream = null }
        }
        runCatching { toClose?.close() }
    }
}

/** 从 ClipboardManager 读取纯文本；真实无内容或非纯文本返回 null，文本 URI 读取失败抛异常由调用方类型化失败。 */
internal fun readClipboardPlainText(context: Context, manager: ClipboardManager): String? {
    val clip = manager.primaryClip ?: return null
    return readClipboardPlainText(context, clip)
}

internal fun readClipboardPlainText(
    context: Context,
    clip: ClipData,
    cancellation: ClipboardUriReadCancellation? = null,
): String? {
    if (clip.itemCount <= 0) return null
    val item = clip.getItemAt(0) ?: return null
    item.text?.toString()?.let { return it }
    item.htmlText?.toString()?.let { return it }
    // content URI 仅当显式标记为 text/plain 时解析文本；text/uri-list、图片等非纯文本仍返回 null。
    if (clip.description.getMimeType(0) != ClipDescription.MIMETYPE_TEXT_PLAIN) return null
    val uri = item.uri ?: return null
    fun ensureActive() {
        if (cancellation?.isCanceled == true) throw IllegalStateException("剪贴板文本 URI 读取已取消")
    }
    ensureActive()
    val stream = context.contentResolver.openInputStream(uri)
        ?: throw IllegalStateException("无法打开剪贴板文本 URI")
    cancellation?.register(stream)
    ensureActive()
    return stream.bufferedReader(Charsets.UTF_8).use { reader ->
        val out = StringBuilder()
        val buffer = CharArray(8_192)
        while (true) {
            ensureActive()
            val count = reader.read(buffer)
            if (count < 0) break
            if (out.length + count > MAX_CLIPBOARD_TEXT_CHARS) {
                throw IllegalStateException("剪贴板文本超过 $MAX_CLIPBOARD_TEXT_CHARS 字符上限")
            }
            out.append(buffer, 0, count)
        }
        ensureActive()
        out.toString()
    }
}

/** 瞬态聚焦读取结果：仅获焦完成可返回 Read(null) 表示确认为空；超时与失败必须显式区分。 */
internal sealed interface ClipboardFocusReadResult {
    data class Read(val text: String?) : ClipboardFocusReadResult
    data object TimedOut : ClipboardFocusReadResult
    data class Failed(val reason: String) : ClipboardFocusReadResult
}

internal interface ClipboardFocusReader {
    fun readWithFocus(stop: com.obot.app.agent.HardStopController? = null): ClipboardFocusReadResult
}

/** 写系统剪贴板并经 1px 透明瞬态页立即交还焦点；全程不发送任何外设键盘或 Ctrl+V 指令。 */
class AndroidClipboardWriter(
    private val context: Context,
    private val timeoutMs: Long = PASTE_TIMEOUT_MS,
) : ClipboardWriter {
    override fun writeAndReturnFocus(text: String): Boolean {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "剪贴板写入必须在后台线程调用，否则瞬态页无法结束并交还焦点"
        }
        val completed = CountDownLatch(1)
        val requestId = PasteCallbackRegistry.register {
            completed.countDown()
        }
        TransientClipboardActivity.stageText(requestId, text)
        val finished = try {
            val intent = Intent(context, TransientClipboardActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                .putExtra(TransientClipboardActivity.EXTRA_REQUEST_ID, requestId)
            context.startActivity(intent)
            completed.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            false
        }
        if (!finished) {
            PasteCallbackRegistry.cancel(requestId)
            TransientClipboardActivity.clearText(requestId)
            return false
        }
        return TransientClipboardActivity.consumeResult(requestId)
    }

    override fun clearSensitiveResidual(): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // 前台直查路径（测试与前台调用）：读回有效，写入后立即复核为空。
            return runCatching {
                val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: return false
                manager.setPrimaryClip(sensitivePlainClip(""))
                // 读回 null 按未验证 fail-closed（t0113 f0005）：仅显式空文本判已清空。
                val clip = manager.primaryClip ?: return false
                clip.itemCount > 0 &&
                    clip.getItemAt(0)?.coerceToText(context)?.toString().isNullOrEmpty()
            }.getOrDefault(false)
        }
        // 后台路径：直读 primaryClip 在非聚焦下恒空不可信，经瞬态页聚焦写入并读回比对（t0113）。
        return runCatching { writeAndReturnFocus("") }.getOrDefault(false)
    }
}

/** 后台剪贴板读取：拉起无动画透明瞬态页获焦后读取 primaryClip，超时或撤销后迟到窗口静默销毁。 */
internal class AndroidClipboardReader(
    private val context: Context,
    private val timeoutMs: Long = PASTE_TIMEOUT_MS,
) : ClipboardFocusReader {
    override fun readWithFocus(stop: com.obot.app.agent.HardStopController?): ClipboardFocusReadResult {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "剪贴板聚焦读取必须在后台线程调用，否则无法等待瞬态窗口交还焦点"
        }
        val completed = CountDownLatch(1)
        val requestId = PasteCallbackRegistry.register { completed.countDown() }
        TransientClipboardActivity.stageRead(requestId)
        val wakeOnStop: () -> Unit = { completed.countDown() }
        stop?.register(wakeOnStop)
        var resultConsumed = false
        var interrupted = false
        try {
            val launched = try {
                val intent = Intent(context, TransientClipboardActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    .putExtra(TransientClipboardActivity.EXTRA_REQUEST_ID, requestId)
                    .putExtra(TransientClipboardActivity.EXTRA_OPERATION, TransientClipboardActivity.OPERATION_READ)
                context.startActivity(intent)
                true
            } catch (_: Exception) {
                false
            }
            if (!launched) return ClipboardFocusReadResult.Failed("无法拉起剪贴板读取窗口")
            val finished = try {
                completed.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                interrupted = true
                return ClipboardFocusReadResult.Failed("读取已中断")
            }
            if (stop?.isStopped() == true) return ClipboardFocusReadResult.Failed("已停止")
            if (!finished) return ClipboardFocusReadResult.TimedOut
            val result = TransientClipboardActivity.consumeReadResult(requestId)
                ?: return ClipboardFocusReadResult.Failed("剪贴板读取未返回结果")
            resultConsumed = true
            return result
        } finally {
            stop?.unregister(wakeOnStop)
            val restoreInterrupt = interrupted || Thread.currentThread().isInterrupted
            // 所有异常/中断/超时退出路径统一清理；仅正常消费结果保留现状（结果已被 remove）。
            if (!resultConsumed) {
                // 清理需等待瞬态窗口 onDestroy 交还焦点，先暂清中断标志避免 await 立即抛出，完成后恢复。
                if (restoreInterrupt) Thread.interrupted()
                try {
                    cleanup(requestId)
                } finally {
                    if (restoreInterrupt) Thread.currentThread().interrupt()
                }
            } else if (interrupted) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun cleanup(requestId: Int) {
        PasteCallbackRegistry.cancel(requestId)
        // 有已拉起窗口时等待其 onDestroy，确保交还前台焦点后才释放执行槽/返回响应。
        TransientClipboardActivity.cancelRead(requestId, awaitClosedMs = 500L)
    }
}

/** text/plain URI 后台读取句柄：超时/取消/停止时中断线程并关闭输入流，避免阻塞线程与引用累积。 */
private class ClipboardUriReadHandle(
    private val context: Context,
    private val clip: ClipData,
    private val onFinished: (ClipboardFocusReadResult) -> Unit,
) {
    private val cancellation = ClipboardUriReadCancellation()
    private val lock = Any()
    private var canceled = false
    private var thread: Thread? = null

    fun start() {
        val worker = Thread({
            val outcome = runCatching {
                ClipboardFocusReadResult.Read(readClipboardPlainText(context, clip, cancellation))
            }.getOrElse { error ->
                ClipboardFocusReadResult.Failed("读取剪贴板失败：${error.message ?: error.javaClass.simpleName}")
            }
            if (synchronized(lock) { !canceled }) onFinished(outcome)
        }, "obot-clipboard-uri-read").apply { isDaemon = true }
        val shouldStart = synchronized(lock) {
            if (canceled) {
                false
            } else {
                thread = worker
                true
            }
        }
        if (shouldStart) worker.start()
    }

    fun cancel() {
        val active = synchronized(lock) {
            canceled = true
            thread.also { thread = null }
        }
        cancellation.cancel()
        active?.interrupt()
    }
}

/** 1px 透明瞬态页：短暂取得窗口焦点写入系统剪贴板后立即关闭，将焦点交还原前台应用。 */
class TransientClipboardActivity : Activity() {
    private val written = AtomicBoolean(false)
    private val readDone = AtomicBoolean(false)
    private var requestId: Int = 0
    private var operation: String = OPERATION_WRITE
    private val fallbackCommit = Runnable { commitAndFinish(fromFocus = false) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestId = intent.getIntExtra(EXTRA_REQUEST_ID, 0)
        operation = intent.getStringExtra(EXTRA_OPERATION) ?: OPERATION_WRITE
        if (operation == OPERATION_READ) {
            // 与 cancelRead 同锁完成「检查 pending + 登记活动」原子化，避免清理落在两步之间漏关窗口。
            val registered = synchronized(readLock) {
                if (!pendingReads.contains(requestId)) {
                    false
                } else {
                    activeReadActivities[requestId] = java.lang.ref.WeakReference(this)
                    true
                }
            }
            if (!registered) {
                // 已超时取消或迟到的读取窗口：立即静默关闭，不读取不回调。
                finishWithoutAnimation()
                return
            }
        } else if (!hasStagedText(requestId)) {
            // 无待写文本（旧调用方或直接拉起）时立即关闭交还焦点
            finishWithoutAnimation()
        }
    }

    override fun onResume() {
        super.onResume()
        if (operation == OPERATION_WRITE && hasStagedText(requestId)) {
            window?.decorView?.postDelayed(fallbackCommit, FALLBACK_COMMIT_DELAY_MS)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        if (operation == OPERATION_READ) {
            if (hasPendingRead(requestId)) {
                commitReadAndFinish()
            } else if (!isFinishing) {
                finishWithoutAnimation()
            }
        } else if (hasStagedText(requestId)) {
            commitAndFinish(fromFocus = true)
        }
    }

    override fun onDestroy() {
        window?.decorView?.removeCallbacks(fallbackCommit)
        super.onDestroy()
        if (operation == OPERATION_READ) {
            var closed: CountDownLatch? = null
            var uriHandle: ClipboardUriReadHandle? = null
            synchronized(readLock) {
                pendingReads.remove(requestId)
                activeReadActivities.remove(requestId)
                closed = readClosedWaiters.remove(requestId)
                uriHandle = activeUriReadHandles.remove(requestId)
            }
            uriHandle?.cancel()
            closed?.countDown()
        } else {
            stagedTexts.remove(requestId)
        }
        PasteCallbackRegistry.fire(requestId)
    }

    private fun commitReadAndFinish() {
        if (!readDone.compareAndSet(false, true)) return
        window?.decorView?.removeCallbacks(fallbackCommit)
        val appContext = applicationContext
        val manager = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (manager == null) {
            storeReadOutcome(ClipboardFocusReadResult.Failed("剪贴板服务不可用"))
            finishWithoutAnimation()
            return
        }
        val clip = try {
            manager.primaryClip
        } catch (error: Exception) {
            storeReadOutcome(
                ClipboardFocusReadResult.Failed("读取剪贴板失败：${error.message ?: error.javaClass.simpleName}"),
            )
            finishWithoutAnimation()
            return
        }
        var needsUriRead = false
        val immediate = try {
            val item = if (clip != null && clip.itemCount > 0) clip.getItemAt(0) else null
            when {
                clip == null || item == null -> ClipboardFocusReadResult.Read(null)
                item.text != null -> ClipboardFocusReadResult.Read(item.text?.toString())
                item.htmlText != null -> ClipboardFocusReadResult.Read(item.htmlText?.toString())
                clip.description.getMimeType(0) == ClipDescription.MIMETYPE_TEXT_PLAIN && item.uri != null -> {
                    needsUriRead = true
                    null
                }
                else -> ClipboardFocusReadResult.Read(null)
            }
        } catch (error: Exception) {
            ClipboardFocusReadResult.Failed("读取剪贴板失败：${error.message ?: error.javaClass.simpleName}")
        }
        if (!needsUriRead) {
            storeReadOutcome(requireNotNull(immediate))
            finishWithoutAnimation()
            return
        }
        // text/plain content URI 的流读取与字符上限校验放到可取消后台句柄，避免慢 provider/大文本阻塞主线程。
        val handle = ClipboardUriReadHandle(appContext, clip!!) { outcome ->
            storeReadOutcome(outcome)
            synchronized(readLock) { activeUriReadHandles.remove(requestId) }
            android.os.Handler(Looper.getMainLooper()).post {
                if (!isFinishing && !isDestroyed) finishWithoutAnimation()
            }
        }
        val registered = synchronized(readLock) {
            if (pendingReads.contains(requestId)) {
                activeUriReadHandles[requestId] = handle
                true
            } else {
                false
            }
        }
        if (registered) handle.start()
    }

    private fun storeReadOutcome(outcome: ClipboardFocusReadResult) {
        synchronized(readLock) {
            if (pendingReads.remove(requestId)) {
                readResults[requestId] = outcome
            } else {
                // 已被取消的请求绝不残留结果明文。
                readResults.remove(requestId)
            }
        }
    }

    private fun commitAndFinish(fromFocus: Boolean) {
        if (!written.compareAndSet(false, true)) return
        window?.decorView?.removeCallbacks(fallbackCommit)
        val text = stagedTexts.remove(requestId)
        if (text != null) {
            val ok = runCatching {
                val manager = applicationContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: return@runCatching false
                manager.setPrimaryClip(sensitivePlainClip(text))
                if (fromFocus) {
                    // 聚焦提交：窗口内读回比对，杜绝后台直读恒空假阳性（t0113）。
                    manager.primaryClip?.getItemAt(0)?.coerceToText(applicationContext)?.toString() == text
                } else {
                    // 未聚焦 fallback 只落盘不冒称已复核（t0113 f0004）：读回在无焦点时不可信，
                    // 以写入无异常为准；残留清理由调用方后续清空路径兜底。
                    true
                }
            }.getOrDefault(false)
            writeResults[requestId] = ok
        }
        finishWithoutAnimation()
    }

    @Suppress("DEPRECATION")
    private fun finishWithoutAnimation() {
        finish()
        overridePendingTransition(0, 0)
    }

    companion object {
        const val EXTRA_REQUEST_ID = "obot_paste_request_id"
        const val EXTRA_OPERATION = "obot_clipboard_operation"
        const val OPERATION_WRITE = "write"
        const val OPERATION_READ = "read"
        private val stagedTexts = ConcurrentHashMap<Int, String>()
        private val writeResults = ConcurrentHashMap<Int, Boolean>()
        private val readLock = Any()
        private val pendingReads = ConcurrentHashMap.newKeySet<Int>()
        private val readResults = ConcurrentHashMap<Int, ClipboardFocusReadResult>()
        private val activeReadActivities =
            ConcurrentHashMap<Int, java.lang.ref.WeakReference<TransientClipboardActivity>>()
        private val readClosedWaiters = ConcurrentHashMap<Int, CountDownLatch>()
        private val activeUriReadHandles = ConcurrentHashMap<Int, ClipboardUriReadHandle>()

        internal fun stageText(requestId: Int, text: String) {
            stagedTexts[requestId] = text
        }

        internal fun clearText(requestId: Int) {
            stagedTexts.remove(requestId)
            writeResults.remove(requestId)
        }

        internal fun consumeResult(requestId: Int): Boolean =
            writeResults.remove(requestId) ?: false

        internal fun stageRead(requestId: Int) {
            synchronized(readLock) { pendingReads.add(requestId) }
        }

        /** 取消读取：清理暂存/结果/回调，静默关闭已在场瞬态窗口，可按需等待其销毁交还焦点。 */
        internal fun cancelRead(requestId: Int, awaitClosedMs: Long = 0L) {
            val closed = CountDownLatch(1)
            var uriHandle: ClipboardUriReadHandle? = null
            val activity = synchronized(readLock) {
                pendingReads.remove(requestId)
                readResults.remove(requestId)
                readClosedWaiters[requestId] = closed
                uriHandle = activeUriReadHandles.remove(requestId)
                val active = activeReadActivities.remove(requestId)?.get()
                if (active == null) readClosedWaiters.remove(requestId)
                active
            }
            uriHandle?.cancel()
            if (activity == null) return
            android.os.Handler(Looper.getMainLooper()).post {
                if (!activity.isFinishing) {
                    activity.finishWithoutAnimation()
                } else if (activity.isDestroyed) {
                    closed.countDown()
                }
            }
            if (awaitClosedMs > 0L) {
                try {
                    closed.await(awaitClosedMs, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            synchronized(readLock) { readClosedWaiters.remove(requestId) }
        }

        internal fun consumeReadResult(requestId: Int): ClipboardFocusReadResult? =
            synchronized(readLock) { readResults.remove(requestId) }

        internal fun pendingResultCount(): Int = writeResults.size + readResults.size

        internal fun pendingStagedCount(): Int = stagedTexts.size

        internal fun pendingReadCount(): Int = pendingReads.size

        private fun hasStagedText(requestId: Int): Boolean =
            stagedTexts.containsKey(requestId)

        private fun hasPendingRead(requestId: Int): Boolean =
            synchronized(readLock) { pendingReads.contains(requestId) }
    }
}
