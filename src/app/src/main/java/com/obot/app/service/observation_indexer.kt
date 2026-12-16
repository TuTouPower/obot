package com.obot.app.service

import android.view.accessibility.AccessibilityWindowInfo
import com.obot.app.agent.AgentPackages
import com.obot.app.agent.HorizontalPosition
import com.obot.app.agent.IndexedElement
import com.obot.app.agent.IndexedObservation
import com.obot.app.agent.ScreenZone
import com.obot.app.input.boundsToNormalizedCenter
import kotlin.math.abs

internal object ObservationIndexer {
    const val DEFAULT_MAX_NODES = 48
    const val DEFAULT_MAX_BYTES = 2_400
    private const val TOP_ZONE_MAX_Y = 140
    private const val BOTTOM_ZONE_MIN_Y = 860
    private const val MIN_LABELED_FOR_TEXT_DENSE = 3
    private const val ROW_Y_TOLERANCE = 24

    private data class CandidateNode(
        val node: ObservedNode,
        val fromOverlay: Boolean,
        val zone: ScreenZone,
        val centerX: Int,
        val centerY: Int,
        val normBounds: com.obot.app.agent.NormalizedRect,
    )

    fun isObservableWindowType(type: Int): Boolean =
        type == AccessibilityWindowInfo.TYPE_APPLICATION || type == AccessibilityWindowInfo.TYPE_SYSTEM

    private fun isPassiveSystemOverlay(win: ObservedWindow): Boolean {
        if (win.type != AccessibilityWindowInfo.TYPE_SYSTEM) return false
        if (win.isActive) return false
        return win.packageName.isBlank() && win.nodes.isEmpty() ||
            win.packageName == "com.android.systemui" ||
            win.packageName.contains("inputmethod", ignoreCase = true)
    }

    /** 选择当前主观测窗口：优先有包名的活跃/非噪声系统或应用窗口，避免空包名占位覆盖有效弹窗与兜底树。 */
    fun selectActiveWindow(windows: List<ObservedWindow>): ObservedWindow? {
        val observable = windows.filter { isObservableWindowType(it.type) }
        return observable.firstOrNull { it.isActive && it.packageName.isNotEmpty() && !isPassiveSystemOverlay(it) }
            ?: observable.firstOrNull { it.packageName.isNotEmpty() && !isPassiveSystemOverlay(it) }
            ?: observable.firstOrNull { it.isActive && !isPassiveSystemOverlay(it) }
            ?: observable.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            ?: observable.firstOrNull()
    }

    fun selectObservableAppWindows(windows: List<ObservedWindow>): List<ObservedWindow> {
        val active = selectActiveWindow(windows) ?: return emptyList()
        val result = mutableListOf<ObservedWindow>()
        for (win in windows) {
            if (!isObservableWindowType(win.type)) continue
            if (isPassiveSystemOverlay(win)) continue
            if (win !== active && isSystemBarNoisePackage(win.packageName, active.packageName)) continue
            if (win !== active && AgentPackages.isSelfPackage(win.packageName) && !AgentPackages.isSelfPackage(active.packageName)) {
                continue
            }
            result.add(win)
        }
        if (active !in result) {
            result.add(0, active)
        }
        return result
    }

    fun buildIndexedObservation(
        windows: List<ObservedWindow>,
        screenWidth: Int,
        screenHeight: Int,
        maxNodes: Int = DEFAULT_MAX_NODES,
        maxBytes: Int = DEFAULT_MAX_BYTES,
        allowPasswordTargets: Boolean = false,
    ): IndexedObservation {
        val imeVisible = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val active = selectActiveWindow(windows)
        val appWindows = selectObservableAppWindows(windows)
        if (active == null || appWindows.isEmpty()) {
            return IndexedObservation(
                foregroundPackage = "",
                windowCount = 0,
                overlayWindowPresent = false,
                imeVisible = imeVisible,
                elements = emptyList(),
                formattedText = "",
                shownCount = 0,
                omittedCount = 0,
                imageOrCanvasHeavy = true,
            )
        }

        val overlayPresent = appWindows.any { it !== active }
        val candidates = mutableListOf<CandidateNode>()
        var unlabeledInteractiveCount = 0

        for (win in appWindows) {
            val isOverlay = win !== active
            for (node in win.nodes) {
                // 自身窗口可编辑字段一律脱敏（t0113）：设置/密钥值不进入模型观察，与密码框掩码同源。
                val selfSensitive = AgentPackages.isSelfPackage(win.packageName) && node.editable
                val passwordMasked = selfSensitive || (node.password && !allowPasswordTargets)
                val safeLabel = if (passwordMasked) "***" else node.label.trim()
                val isScrollableContainer = node.scrollable && !node.password
                val hasIdentity = safeLabel.isNotEmpty() || node.editable || node.password ||
                    (node.clickable && node.viewId.isNotBlank()) || isScrollableContainer
                if (!hasIdentity && !node.clickable) continue
                val center = boundsToNormalizedCenter(node.bounds, screenWidth, screenHeight) ?: continue
                if (!hasIdentity) {
                    unlabeledInteractiveCount++
                    continue
                }
                val normBounds = boundsToNormalizedRect(node.bounds, screenWidth, screenHeight) ?: continue
                if (!passwordMasked && safeLabel.isEmpty() && node.clickable) {
                    unlabeledInteractiveCount++
                }
                val zone = classifyZone(center.y)
                candidates.add(
                    CandidateNode(
                        node = if (passwordMasked) node.copy(label = "***", actualText = "") else node,
                        fromOverlay = isOverlay,
                        zone = zone,
                        centerX = center.x,
                        centerY = center.y,
                        normBounds = normBounds,
                    )
                )
            }
        }

        val ordered = candidates.sortedWith(
            compareBy<CandidateNode> { it.zone.ordinal }
                .thenBy { if (it.fromOverlay) 0 else 1 }
                .thenBy { it.node.bounds.top }
                .thenBy { it.node.bounds.left }
        )

        val rawElements = ordered.mapIndexed { idx, item ->
            val number = idx + 1
            val role = when {
                item.node.password -> "密码框"
                item.node.editable -> "输入框"
                item.node.clickable -> "可点"
                item.node.scrollable -> "列表"
                else -> "文本"
            }
            IndexedElement(
                ref = "@$number",
                index = number,
                zone = item.zone,
                role = role,
                label = if (item.node.password && !allowPasswordTargets) "***" else item.node.label.replace('\n', ' ').trim(),
                viewId = item.node.viewId,
                centerX = item.centerX,
                centerY = item.centerY,
                bounds = item.normBounds,
                clickable = item.node.clickable,
                editable = item.node.editable,
                password = item.node.password,
                enabled = item.node.enabled,
                focused = item.node.focused,
                checked = item.node.checked,
                selected = item.node.selected,
                fromOverlayWindow = item.fromOverlay,
                scrollable = item.node.scrollable,
            )
        }
        val indexedElements = rawElements.map { element ->
            element.copy(horizontalPosition = horizontalPositionOf(element, rawElements))
        }

        val (formatted, shownCount) = renderBudgetedView(
            elements = indexedElements,
            maxNodes = maxNodes.coerceAtLeast(0),
            maxBytes = maxBytes.coerceAtLeast(64),
        )
        val omittedCount = (indexedElements.size - shownCount).coerceAtLeast(0)
        val labeledCount = indexedElements.count { !it.password && it.label.isNotBlank() }
        val visualHeavy = indexedElements.isEmpty() ||
            labeledCount < MIN_LABELED_FOR_TEXT_DENSE ||
            unlabeledInteractiveCount > labeledCount

        return IndexedObservation(
            foregroundPackage = active.packageName,
            windowCount = appWindows.size,
            overlayWindowPresent = overlayPresent,
            imeVisible = imeVisible,
            elements = indexedElements,
            formattedText = formatted,
            shownCount = shownCount,
            omittedCount = omittedCount,
            imageOrCanvasHeavy = visualHeavy,
            unlabeledInteractiveCount = unlabeledInteractiveCount,
            hasScrollableContainer = indexedElements.any { it.scrollable },
        )
    }

    private fun renderBudgetedView(
        elements: List<IndexedElement>,
        maxNodes: Int,
        maxBytes: Int,
    ): Pair<String, Int> {
        if (elements.isEmpty() || maxNodes == 0) {
            if (elements.isEmpty()) return "" to 0
            return buildTruncationNotice(elements.size) to 0
        }
        val chosen = LinkedHashSet<Int>()
        var usedBytes = 0

        fun zoneHeaderCost(zone: ScreenZone): Int = "[${zone.title}]\n".toByteArray(Charsets.UTF_8).size

        fun tryShow(el: IndexedElement) {
            if (chosen.size >= maxNodes || el.index in chosen) return
            val line = el.formatCompactLine()
            val headerCost = if (elements.any { it.zone == el.zone && it.index in chosen }) 0 else zoneHeaderCost(el.zone)
            val lineCost = line.toByteArray(Charsets.UTF_8).size + 1
            if (chosen.isNotEmpty() && usedBytes + headerCost + lineCost > maxBytes) return
            chosen.add(el.index)
            usedBytes += headerCost + lineCost
        }

        // 截断时优先保留可编辑输入框与搜索框，避免顶部搜索框被长列表项挤出索引视图。
        for (el in elements) {
            if (el.editable && !el.password) tryShow(el)
        }
        for (el in elements) tryShow(el)

        val shownByZone = linkedMapOf<ScreenZone, MutableList<String>>()
        for (el in elements) {
            if (el.index !in chosen) continue
            shownByZone.getOrPut(el.zone) { mutableListOf() }.add(el.formatCompactLine())
        }

        val omitted = elements.size - chosen.size
        val text = buildString {
            for ((zone, lines) in shownByZone) {
                if (isNotEmpty()) append('\n')
                append('[').append(zone.title).append(']')
                for (line in lines) {
                    append('\n').append(line)
                }
            }
            if (omitted > 0) {
                if (isNotEmpty()) append('\n')
                append(buildTruncationNotice(omitted))
            }
        }
        return text to chosen.size
    }

    /** 仅当同一水平行存在多个并列可交互控件时输出左/中/右方位，单列列表不增加噪声。 */
    private fun horizontalPositionOf(element: IndexedElement, all: List<IndexedElement>): HorizontalPosition? {
        if (element.password || element.label.isBlank()) return null
        if (!element.clickable && !element.editable) return null
        val peers = all.count { other ->
            !other.password && other.label.isNotBlank() &&
                (other.clickable || other.editable) &&
                abs(other.centerY - element.centerY) <= ROW_Y_TOLERANCE
        }
        return if (peers >= 2) HorizontalPosition.fromScreenX(element.centerX) else null
    }

    fun buildTruncationNotice(omittedCount: Int): String =
        "（已省略 $omittedCount 项，当前为部分视图，未出现不代表页面中不存在）"

    private fun classifyZone(centerY: Int): ScreenZone = when {
        centerY < TOP_ZONE_MAX_Y -> ScreenZone.TOP_BAR
        centerY > BOTTOM_ZONE_MIN_Y -> ScreenZone.BOTTOM_BAR
        else -> ScreenZone.CONTENT
    }

    internal fun isSystemBarNoisePackage(pkg: String, activePkg: String): Boolean {
        if (pkg.isBlank()) return false
        if (pkg == activePkg) return false
        return pkg == "com.android.systemui" || pkg.contains("inputmethod", ignoreCase = true)
    }
}
