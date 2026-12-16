package com.obot.app.agent

/** 界面动作前后的结构变化分类。 */
internal enum class StructuralChangeKind {
    APP_OR_PAGE_SWITCH,
    NEW_OVERLAY_OR_DIALOG,
    ELEMENTS_CHANGED,
    VISUAL_CONTENT_CHANGED,
    NO_STRUCTURAL_CHANGE,
    EMPTY_TREE_VISUAL_FALLBACK,
    LEGACY_DIGEST_ONLY,
}

/** 内容主区灰度网格差量判定器，区分真实页面/列表滚动与顶栏时钟或边缘滚动条微变。 */
internal object VisualContentDelta {
    private const val CELL_LUMA_DELTA_THRESHOLD = 14
    private const val MIN_CHANGED_CELL_RATIO = 0.20
    private const val MIN_MEAN_ABS_DIFF = 10.0

    fun hasSubstantiveChange(
        beforeSample: ByteArray?,
        afterSample: ByteArray?,
        beforeDigest: String?,
        afterDigest: String?,
    ): Boolean {
        if (beforeSample != null && afterSample != null &&
            beforeSample.isNotEmpty() && beforeSample.size == afterSample.size
        ) {
            var changedCells = 0
            var totalDiff = 0L
            for (i in beforeSample.indices) {
                val b = beforeSample[i].toInt() and 0xFF
                val a = afterSample[i].toInt() and 0xFF
                val diff = kotlin.math.abs(a - b)
                totalDiff += diff
                if (diff >= CELL_LUMA_DELTA_THRESHOLD) changedCells++
            }
            val changedRatio = changedCells.toDouble() / beforeSample.size.toDouble()
            val meanDiff = totalDiff.toDouble() / beforeSample.size.toDouble()
            return changedRatio >= MIN_CHANGED_CELL_RATIO || meanDiff >= MIN_MEAN_ABS_DIFF
        }
        return beforeDigest != null && afterDigest != null && beforeDigest != afterDigest
    }
}

/** 动作执行后的结构差量与到底检测回执。 */
internal data class ObservationDiff(
    val kind: StructuralChangeKind,
    val hasStructuralChange: Boolean,
    val effectiveChanged: Boolean,
    val swipeBoundarySuspected: Boolean = false,
    val addedElements: List<String> = emptyList(),
    val removedElements: List<String> = emptyList(),
    val summaryText: String,
)

/**
 * 基于前后窗口、无障碍元素结构与自绘主区视觉采样计算诚实变化回执：
 * 1. 区分应用/页面切换、新弹窗出现、控件节点增减、自绘主区视觉内容更新与实质无变化；
 * 2. 在全标注原生页面上，当仅发生顶栏时钟或边缘微变（digest 改变）但窗口与控件结构完全不变时，如实判定结构无变化；
 * 3. 在 `imageOrCanvasHeavy` 自绘混合页面上，当顶部/吸顶固定控件不变时，结合内容主区视觉差量区分真实滚动/点按推进与到底；
 * 4. 滑动动作对比滑前与滑后内容区首尾可见元素（或自绘页视觉内容），未推进时显式标注「列表内容未变化，疑似已到底部或未命中可滚动区域」；
 * 5. 双侧节点树均为空（如纯画布/自绘页）时降级回退为视觉比对并标明「树空仅视觉比对」。
 */
internal object ObservationDiffer {

    fun compute(
        action: AgentAction?,
        beforePkg: String,
        before: IndexedObservation?,
        beforeDigest: String?,
        afterPkg: String,
        after: IndexedObservation?,
        afterDigest: String?,
        beforeSample: ByteArray? = null,
        afterSample: ByteArray? = null,
    ): ObservationDiff {
        val digestChanged = beforeDigest != null && afterDigest != null && beforeDigest != afterDigest
        val visualContentChanged = VisualContentDelta.hasSubstantiveChange(
            beforeSample = beforeSample,
            afterSample = afterSample,
            beforeDigest = beforeDigest,
            afterDigest = afterDigest,
        )
        if (before == null || after == null) {
            return computeMissingIndexDiff(action, beforePkg, afterPkg, visualContentChanged)
        }
        val pkgSwitched = beforePkg != afterPkg && afterPkg.isNotBlank()
        if (before.elements.isEmpty() && after.elements.isEmpty() && !pkgSwitched) {
            return computeEmptyTreeDiff(action, visualContentChanged)
        }
        if (pkgSwitched) {
            return ObservationDiff(
                kind = StructuralChangeKind.APP_OR_PAGE_SWITCH,
                hasStructuralChange = true,
                effectiveChanged = true,
                summaryText = "已切入新应用：$beforePkg -> $afterPkg（可见元素 ${after.elements.size} 项）",
            )
        }
        detectOverlayDiff(before, after)?.let { return it }
        return computeStructuralOrVisualDiff(
            action = action,
            before = before,
            after = after,
            digestChanged = digestChanged,
            visualContentChanged = visualContentChanged,
        )
    }

    private fun computeMissingIndexDiff(
        action: AgentAction?,
        beforePkg: String,
        afterPkg: String,
        visualContentChanged: Boolean,
    ): ObservationDiff {
        val pkgSwitched = beforePkg != afterPkg && afterPkg.isNotBlank()
        val changed = pkgSwitched || visualContentChanged
        val text = when {
            pkgSwitched -> "已切换应用：$beforePkg -> $afterPkg"
            changed -> "画面摘要已变化"
            else -> "画面摘要未变化"
        }
        return ObservationDiff(
            kind = if (pkgSwitched) StructuralChangeKind.APP_OR_PAGE_SWITCH else StructuralChangeKind.LEGACY_DIGEST_ONLY,
            hasStructuralChange = pkgSwitched,
            effectiveChanged = changed,
            swipeBoundarySuspected = action is AgentAction.Swipe && !changed,
            summaryText = text,
        )
    }

    private fun computeEmptyTreeDiff(
        action: AgentAction?,
        visualContentChanged: Boolean,
    ): ObservationDiff {
        val summary = if (visualContentChanged) {
            "树空仅视觉比对：控件树为空，画面视觉内容已变化"
        } else {
            val base = "树空仅视觉比对：控件树为空，画面内容未变化"
            if (action is AgentAction.Swipe) "$base；疑似已到底部或未命中可滚动区域" else base
        }
        return ObservationDiff(
            kind = StructuralChangeKind.EMPTY_TREE_VISUAL_FALLBACK,
            hasStructuralChange = false,
            effectiveChanged = visualContentChanged,
            swipeBoundarySuspected = action is AgentAction.Swipe && !visualContentChanged,
            summaryText = summary,
        )
    }

    private fun detectOverlayDiff(before: IndexedObservation, after: IndexedObservation): ObservationDiff? {
        val beforeOverlays = before.elements.filter { it.fromOverlayWindow }.map(::elementKey).toSet()
        val afterOverlays = after.elements.filter { it.fromOverlayWindow }.map(::elementKey).toSet()
        val newOverlayItems = (afterOverlays - beforeOverlays).toList()
        if ((!before.overlayWindowPresent && after.overlayWindowPresent) || newOverlayItems.isNotEmpty()) {
            val preview = newOverlayItems.take(3).joinToString("、").ifBlank { "顶层浮窗控件" }
            return ObservationDiff(
                kind = StructuralChangeKind.NEW_OVERLAY_OR_DIALOG,
                hasStructuralChange = true,
                effectiveChanged = true,
                addedElements = newOverlayItems.take(4),
                summaryText = "弹出新弹窗/抽屉：$preview",
            )
        }
        return null
    }

    private fun computeStructuralOrVisualDiff(
        action: AgentAction?,
        before: IndexedObservation,
        after: IndexedObservation,
        digestChanged: Boolean,
        visualContentChanged: Boolean,
    ): ObservationDiff {
        val beforeKeys = before.elements.map(::elementKey)
        val afterKeys = after.elements.map(::elementKey)
        val beforeSet = beforeKeys.toSet()
        val afterSet = afterKeys.toSet()
        val added = (afterSet - beforeSet).toList()
        val removed = (beforeSet - afterSet).toList()

        val beforeTopTitle = topBarSignature(before)
        val afterTopTitle = topBarSignature(after)
        val unionSize = (beforeSet union afterSet).size.coerceAtLeast(1)
        val churnRatio = (added.size + removed.size).toDouble() / unionSize.toDouble()
        if (beforeTopTitle.isNotEmpty() && afterTopTitle.isNotEmpty() && beforeTopTitle != afterTopTitle && churnRatio >= 0.45) {
            return ObservationDiff(
                kind = StructuralChangeKind.APP_OR_PAGE_SWITCH,
                hasStructuralChange = true,
                effectiveChanged = true,
                addedElements = added.take(4),
                removedElements = removed.take(4),
                summaryText = "页面切换：$beforeTopTitle -> $afterTopTitle（+${added.size} / -${removed.size}）",
            )
        }

        val isSwipe = action is AgentAction.Swipe
        val visualHeavyHybrid = before.imageOrCanvasHeavy || after.imageOrCanvasHeavy
        val structureUnchanged = added.isEmpty() && removed.isEmpty() && beforeKeys == afterKeys
        val swipeStuckStructurally = isSwipe && !didContentZoneAdvance(before, after)

        if (visualHeavyHybrid && (structureUnchanged || swipeStuckStructurally)) {
            return computeVisualHeavyDiff(
                isSwipe = isSwipe,
                digestChanged = digestChanged,
                visualContentChanged = visualContentChanged,
                added = added,
                removed = removed,
            )
        }

        if (structureUnchanged) {
            return buildNoChangeDiff(
                isSwipe = swipeStuckStructurally,
                digestChanged = digestChanged,
                pixelJitterNote = "界面结构无变化（仅像素微变，窗口与控件树未变）",
            )
        }

        val parts = buildList {
            if (added.isNotEmpty()) add("+新增[${added.take(3).joinToString("、")}]")
            if (removed.isNotEmpty()) add("-消失[${removed.take(3).joinToString("、")}]")
            if (isEmpty()) add("控件顺序或状态已更新")
            if (swipeStuckStructurally) add("列表内容未变化，疑似已到底部或未命中可滚动区域")
        }
        val effectiveProgressed = !swipeStuckStructurally
        return ObservationDiff(
            kind = if (effectiveProgressed) StructuralChangeKind.ELEMENTS_CHANGED else StructuralChangeKind.NO_STRUCTURAL_CHANGE,
            hasStructuralChange = effectiveProgressed,
            effectiveChanged = effectiveProgressed,
            swipeBoundarySuspected = swipeStuckStructurally,
            addedElements = added.take(4),
            removedElements = removed.take(4),
            summaryText = "控件结构变化：${parts.joinToString("；")}",
        )
    }

    private fun computeVisualHeavyDiff(
        isSwipe: Boolean,
        digestChanged: Boolean,
        visualContentChanged: Boolean,
        added: List<String>,
        removed: List<String>,
    ): ObservationDiff = if (visualContentChanged) {
        ObservationDiff(
            kind = StructuralChangeKind.VISUAL_CONTENT_CHANGED,
            hasStructuralChange = false,
            effectiveChanged = true,
            swipeBoundarySuspected = false,
            addedElements = added.take(4),
            removedElements = removed.take(4),
            summaryText = "自绘/图像主区视觉内容已更新（原生控件树仅含固定栏位）",
        )
    } else {
        buildNoChangeDiff(
            isSwipe = isSwipe,
            digestChanged = digestChanged,
            pixelJitterNote = "界面结构无变化（仅边缘微变，自绘主区未推进）",
        )
    }

    private fun buildNoChangeDiff(
        isSwipe: Boolean,
        digestChanged: Boolean,
        pixelJitterNote: String,
    ): ObservationDiff {
        val baseNote = if (digestChanged) pixelJitterNote else "界面结构无变化"
        val fullSummary = if (isSwipe) {
            "$baseNote；列表内容未变化，疑似已到底部或未命中可滚动区域"
        } else {
            baseNote
        }
        return ObservationDiff(
            kind = StructuralChangeKind.NO_STRUCTURAL_CHANGE,
            hasStructuralChange = false,
            effectiveChanged = false,
            swipeBoundarySuspected = isSwipe,
            summaryText = fullSummary,
        )
    }

    private fun didContentZoneAdvance(
        before: IndexedObservation,
        after: IndexedObservation,
    ): Boolean {
        val beforeContent = extractContentLabels(before)
        val afterContent = extractContentLabels(after)
        if (beforeContent.isEmpty() && afterContent.isEmpty()) return false
        if (beforeContent != afterContent) {
            val beforeEdge = beforeContent.firstOrNull() to beforeContent.lastOrNull()
            val afterEdge = afterContent.firstOrNull() to afterContent.lastOrNull()
            if (beforeEdge != afterEdge) return true
            if (beforeContent.toSet() != afterContent.toSet()) return true
        }
        return false
    }

    private fun extractContentLabels(obs: IndexedObservation): List<String> {
        val contentZone = obs.elements.filter { it.zone == ScreenZone.CONTENT && !it.password }
        val source = contentZone.ifEmpty { obs.elements.filter { !it.password } }
        return source.mapNotNull { elem ->
            val text = elem.label.trim().ifEmpty { elem.viewId.substringAfterLast('/').trim() }
            text.takeIf { it.isNotEmpty() }
        }
    }

    private fun topBarSignature(obs: IndexedObservation): String =
        obs.elements
            .filter { it.zone == ScreenZone.TOP_BAR && !it.password && it.label.isNotBlank() }
            .joinToString("|") { it.label.trim() }

    private fun elementKey(elem: IndexedElement): String {
        val text = if (elem.password) "***" else elem.label.trim()
        val id = elem.viewId.substringAfterLast('/').trim()
        val identity = when {
            text.isNotEmpty() -> text.take(28)
            id.isNotEmpty() -> "#$id"
            else -> "${elem.zone.name}@${elem.centerX / 50},${elem.centerY / 50}"
        }
        val stateFlags = buildList {
            if (!elem.enabled) add("禁用")
            if (elem.checked) add("已勾选")
            if (elem.selected) add("已选中")
        }
        return if (stateFlags.isEmpty()) {
            "${elem.role}:$identity"
        } else {
            "${elem.role}:$identity[${stateFlags.joinToString(",")}]"
        }
    }
}
