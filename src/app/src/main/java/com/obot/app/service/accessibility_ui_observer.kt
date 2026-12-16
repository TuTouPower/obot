package com.obot.app.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.obot.app.agent.AgentPackages
import com.obot.app.agent.ClickableTarget
import com.obot.app.agent.EditableFieldState
import com.obot.app.agent.ElementTargetResolver
import com.obot.app.agent.IndexedObservation
import com.obot.app.agent.NormalizedRect
import com.obot.app.agent.TargetResolution
import com.obot.app.agent.UiObserver
import com.obot.app.agent.UiSnapshot
import com.obot.app.input.boundsToNormalizedCenter
import com.obot.app.input.clampVisibleBounds
import com.obot.app.input.isSelfOrParentClickable
import com.obot.app.input.safeRecycle
import kotlin.math.roundToInt

private const val MAX_SUMMARY_ELEMENTS = 48
private const val DEFAULT_SCREEN_WIDTH = 1080
private const val DEFAULT_SCREEN_HEIGHT = 2400

internal data class ObservedNode(
    val label: String,
    val bounds: Rect,
    val clickable: Boolean,
    val editable: Boolean,
    val password: Boolean,
    val actualText: String = label,
    val focused: Boolean = false,
    val enabled: Boolean = true,
    val viewId: String = "",
    val checked: Boolean = false,
    val selected: Boolean = false,
    val scrollable: Boolean = false,
    val className: String = "",
)

internal data class ObservedWindow(
    val type: Int,
    val isActive: Boolean,
    val packageName: String,
    val nodes: List<ObservedNode>,
    val bounds: Rect = Rect(),
    val windowId: Int = -1,
)

internal fun boundsToNormalizedRect(
    bounds: Rect,
    screenWidth: Int,
    screenHeight: Int,
): NormalizedRect? {
    val visible = clampVisibleBounds(bounds, screenWidth, screenHeight) ?: return null
    val left = (visible.left.toDouble() / screenWidth * 1000.0).roundToInt().coerceIn(0, 1000)
    val top = (visible.top.toDouble() / screenHeight * 1000.0).roundToInt().coerceIn(0, 1000)
    val right = (visible.right.toDouble() / screenWidth * 1000.0).roundToInt().coerceIn(0, 1000)
    val bottom = (visible.bottom.toDouble() / screenHeight * 1000.0).roundToInt().coerceIn(0, 1000)
    if (right <= left || bottom <= top) return null
    return NormalizedRect(left, top, right, bottom)
}

internal fun buildUiSnapshot(
    windows: List<ObservedWindow>,
    locked: Boolean,
    secureFrame: Boolean,
    packageAllowed: (String) -> Boolean = AgentPackages::isAllowed,
    screenWidth: Int = DEFAULT_SCREEN_WIDTH,
    screenHeight: Int = DEFAULT_SCREEN_HEIGHT,
    allowProtectedFields: Boolean = false,
): UiSnapshot {
    val active = activeAppWindow(windows)
    val appWindows = ObservationIndexer.selectObservableAppWindows(windows).ifEmpty { listOfNotNull(active) }
    val foregroundPackage = active?.packageName.orEmpty()
    val hasPassword = appWindows.any { win -> win.nodes.any { it.password } }
    val allowed = foregroundPackage.isNotEmpty() && packageAllowed(foregroundPackage)
    val incomingCall = CallScreenDetector.isIncomingCallScreen(active)
    val callBanners = if (incomingCall) {
        emptyList()
    } else {
        CallScreenDetector.detectCallBannerRegions(windows, active, screenWidth, screenHeight)
    }
    val editableFields = appWindows
        .flatMap { win ->
            win.nodes
                .filter { it.editable && (allowProtectedFields || !it.password) }
                .map { node ->
                    EditableFieldState(
                        // 自身窗口编辑值脱敏（t0113）：可编辑字段真实文本不进入快照。
                        text = if (AgentPackages.isSelfPackage(win.packageName)) "***" else node.actualText,
                        focused = node.focused,
                        bounds = boundsToNormalizedRect(node.bounds, screenWidth, screenHeight),
                    )
                }
        }
    val clickableTargets = appWindows
        .flatMap { it.nodes }
        .filter { it.clickable && it.enabled && !it.editable && (it.label.isNotBlank() || it.viewId.isNotBlank()) }
        .mapNotNull { node ->
            val rect = boundsToNormalizedRect(node.bounds, screenWidth, screenHeight) ?: return@mapNotNull null
            ClickableTarget(label = node.label, bounds = rect, viewId = node.viewId)
        }

    return UiSnapshot(
        foregroundPackage = foregroundPackage,
        locked = locked,
        secureFrame = secureFrame,
        passwordField = hasPassword,
        allowedPackage = allowed,
        incomingCall = incomingCall,
        callBannerRegions = callBanners,
        editableFields = editableFields,
        clickableTargets = clickableTargets,
    )
}

internal fun summarizeWindowElements(
    windows: List<ObservedWindow>,
    screenWidth: Int,
    screenHeight: Int,
): List<String> = ObservationIndexer.buildIndexedObservation(
    windows = windows,
    screenWidth = screenWidth,
    screenHeight = screenHeight,
    maxNodes = MAX_SUMMARY_ELEMENTS,
).elements.take(MAX_SUMMARY_ELEMENTS).map { it.formatCompactLine() }

private fun activeAppWindow(windows: List<ObservedWindow>): ObservedWindow? =
    ObservationIndexer.selectActiveWindow(windows)

/** 从无障碍多窗口树实时读取当前活动窗口与顶层弹窗、滤除输入法/系统栏噪声并输出分区 @编号 视图。 */
internal class AccessibilityUiObserver(
    private val serviceProvider: () -> AccessibilityService?,
    private val secureFrameProvider: () -> Boolean = { false },
    private val packageAllowed: (String) -> Boolean = AgentPackages::isAllowed,
    private val transitionRetries: Int = DEFAULT_TRANSITION_RETRIES,
    private val transitionRetryDelayMs: Long = DEFAULT_TRANSITION_RETRY_DELAY_MS,
    private val protectedFieldsAllowed: () -> Boolean = { false },
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
) : UiObserver {
    @Volatile
    private var latestIndexed: IndexedObservation? = null

    override fun snapshot(): UiSnapshot {
        val service = serviceProvider()
            ?: return UiSnapshot(foregroundPackage = "", locked = false, allowedPackage = false)
        var lastSnapshot = snapshotOnce(service)
        var retries = 0
        while (lastSnapshot.foregroundPackage.isEmpty() && !lastSnapshot.locked && retries < transitionRetries) {
            if (transitionRetryDelayMs > 0L) sleeper(transitionRetryDelayMs)
            lastSnapshot = snapshotOnce(service)
            retries++
        }
        return lastSnapshot
    }

    private fun snapshotOnce(service: AccessibilityService): UiSnapshot {
        val metrics = service.resources.displayMetrics
        return buildUiSnapshot(
            windows = collectObservedWindows(service),
            locked = (service as? ObotAccessibilityService)?.isDeviceLocked() == true,
            secureFrame = secureFrameProvider(),
            packageAllowed = packageAllowed,
            screenWidth = metrics.widthPixels,
            screenHeight = metrics.heightPixels,
            allowProtectedFields = protectedFieldsAllowed(),
        )
    }

    override fun observeIndexed(): IndexedObservation? {
        val service = serviceProvider() ?: return null
        val metrics = service.resources.displayMetrics
        val indexed = ObservationIndexer.buildIndexedObservation(
            windows = collectObservedWindows(service),
            screenWidth = metrics.widthPixels,
            screenHeight = metrics.heightPixels,
            allowPasswordTargets = protectedFieldsAllowed(),
        )
        latestIndexed = indexed
        return indexed
    }

    override fun elements(): List<String> {
        val indexed = observeIndexed() ?: return emptyList()
        return indexed.elements.take(MAX_SUMMARY_ELEMENTS).map { it.formatCompactLine() }
    }

    override fun contentSignature(): String? {
        val indexed = observeIndexed() ?: return null
        return indexed.contentSignature()
    }

    /** 完整读取当前活动应用窗口与顶层弹窗可见文本与控件（用于 read_screen 技能，密码框严格排除）。 */
    fun readFullScreenText(maxNodes: Int = 150, maxCharsPerNode: Int = 200): String {
        val service = serviceProvider() ?: return "无障碍服务未就绪"
        val metrics = service.resources.displayMetrics
        val indexed = ObservationIndexer.buildIndexedObservation(
            windows = collectObservedWindows(service),
            screenWidth = metrics.widthPixels,
            screenHeight = metrics.heightPixels,
            maxNodes = maxNodes,
            maxBytes = maxNodes * (maxCharsPerNode + 48),
            allowPasswordTargets = protectedFieldsAllowed(),
        )
        latestIndexed = indexed
        if (indexed.foregroundPackage.isEmpty() && indexed.elements.isEmpty()) {
            return "当前无可读应用窗口"
        }
        val lines = indexed.elements
            .filter { (protectedFieldsAllowed() || !it.password) && (it.label.isNotBlank() || it.editable) }
            .take(maxNodes)
            .map { el ->
                val text = el.label.take(maxCharsPerNode)
                "${el.ref} [${el.role}] $text @(${el.centerX},${el.centerY})"
            }
        val body = if (lines.isEmpty()) "当前画面未读取到文本控件" else lines.joinToString("\n")
        return if (indexed.imageOrCanvasHeavy) {
            "$body\n[提示] 当前页面主体主要为自绘或无文本卡片（含 ${indexed.unlabeledInteractiveCount} 处未标注交互区域），以上文本未涵盖商品与价格详情，请结合截图识别。"
        } else {
            body
        }
    }

    /** 优先按当屏 @编号 精准消歧，其次按文本/viewId 精确与折叠匹配，未命中返回相近候选提示。 */
    fun resolveTarget(target: String): TargetResolution {
        val query = target.trim()
        if (query.isEmpty()) {
            return TargetResolution.NotFound("", emptyList(), "目标控件标识为空")
        }
        val service = serviceProvider()
            ?: return TargetResolution.NotFound(query, emptyList(), "无障碍服务未就绪")
        val metrics = service.resources.displayMetrics
        val live = ObservationIndexer.buildIndexedObservation(
            windows = collectObservedWindows(service),
            screenWidth = metrics.widthPixels,
            screenHeight = metrics.heightPixels,
            allowPasswordTargets = protectedFieldsAllowed(),
        )
        val cached = latestIndexed
        // 同包内页面跳变时 @编号 语义已改变：只有缓存与实时结构树内容签名一致才可复用缓存，
        // 否则一律以最新结构树为准，避免旧 @编号 误点新控件（A20）。
        val pool = if (query.startsWith("@") &&
            cached != null &&
            cached.elements.isNotEmpty() &&
            cached.referenceSignature() == live.referenceSignature()
        ) {
            cached.elements
        } else {
            latestIndexed = live
            live.elements
        }
        return ElementTargetResolver.resolve(query, pool, allowPasswordFields = protectedFieldsAllowed())
    }

    /** 按 @编号、控件文本或 viewId 查找归一化中心坐标（兼容旧接口）。 */
    fun findElementNormalizedCenter(target: String): Pair<Int, Int>? =
        (resolveTarget(target) as? TargetResolution.Matched)?.let { it.centerX to it.centerY }

    private fun collectObservedWindows(service: AccessibilityService): List<ObservedWindow> {
        (service as? ObotAccessibilityService)?.observedWindowsHook?.invoke()?.let { return it }
        val out = mutableListOf<ObservedWindow>()
        for (window in service.windows.orEmpty()) {
            val root = window.root ?: continue
            val windowBounds = Rect()
            window.getBoundsInScreen(windowBounds)
            out.add(readWindowFromRoot(window.type, window.isActive, windowBounds, root, window.id))
        }
        val activeWithPkg = out.any { win ->
            ObservationIndexer.isObservableWindowType(win.type) &&
                win.packageName.isNotEmpty() &&
                !ObservationIndexer.isSystemBarNoisePackage(win.packageName, "")
        }
        if (!activeWithPkg) {
            service.rootInActiveWindow?.let { root ->
                val windowBounds = Rect()
                root.getBoundsInScreen(windowBounds)
                out.add(readWindowFromRoot(AccessibilityWindowInfo.TYPE_APPLICATION, true, windowBounds, root, root.windowId))
            }
        }
        return out
    }

    private fun readWindowFromRoot(
        type: Int,
        isActive: Boolean,
        windowBounds: Rect,
        root: AccessibilityNodeInfo,
        windowId: Int = root.windowId,
    ): ObservedWindow {
        val pkg = root.packageName?.toString().orEmpty()
        val nodes = mutableListOf<ObservedNode>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            extractObservedNode(node)?.let(nodes::add)
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::add)
            }
            node.safeRecycle()
        }
        return ObservedWindow(type, isActive, pkg, nodes, windowBounds, windowId)
    }

    private fun extractObservedNode(node: AccessibilityNodeInfo): ObservedNode? {
        val isPwd = node.isPassword
        val rawActual = if (isPwd || node.isShowingHintText) "" else node.text?.toString()?.trim().orEmpty()
        val label = if (isPwd) "***" else resolveNodeLabel(node, rawActual)
        val className = node.className?.toString().orEmpty()
        val editable = node.isEditable || className.endsWith("EditText")
        val selfClickable = node.isClickable
        val clickable = if (selfClickable) true else isSelfOrParentClickable(node)
        val scrollable = node.isScrollable
        val viewId = node.viewIdResourceName.orEmpty()
        if (!isPwd && label.isEmpty() && !editable && !selfClickable && !(clickable && viewId.isNotEmpty()) && !scrollable) {
            return null
        }
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        return ObservedNode(
            label = label,
            bounds = bounds,
            clickable = clickable,
            editable = editable,
            password = isPwd,
            actualText = rawActual,
            focused = node.isFocused,
            enabled = node.isEnabled,
            viewId = viewId,
            checked = node.isChecked,
            selected = node.isSelected,
            scrollable = scrollable,
            className = className,
        )
    }

    private fun resolveNodeLabel(node: AccessibilityNodeInfo, actualText: String): String {
        if (actualText.isNotEmpty()) return actualText
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (desc.isNotEmpty()) return desc
        return node.hintText?.toString()?.trim().orEmpty()
    }

    companion object {
        const val DEFAULT_TRANSITION_RETRIES = 5
        const val DEFAULT_TRANSITION_RETRY_DELAY_MS = 150L
    }
}
