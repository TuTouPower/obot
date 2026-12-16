package com.obot.app.agent

internal enum class ObservationTier(val label: String) {
    STATUS_ONLY("轻量状态定位"),
    STRUCTURE_ONLY("纯结构文本"),
    STRUCTURE_AND_IMAGE("结构文本+截图"),
}

internal object ObservationTriage {
    const val MIN_TEXT_SUFFICIENT_ELEMENTS = 3

    fun selectTier(
        justRanPureQueryTool: Boolean,
        explicitImageRequested: Boolean,
        screenChangedSinceLastAction: Boolean?,
        elementCount: Int,
        labeledElementCount: Int,
        imageOrCanvasHeavy: Boolean,
        enteredNewPackage: Boolean,
        selfAppForeground: Boolean,
        incompleteOrTransitionedView: Boolean = false,
    ): ObservationTier {
        if (explicitImageRequested) return ObservationTier.STRUCTURE_AND_IMAGE
        if (incompleteOrTransitionedView && !selfAppForeground) return ObservationTier.STRUCTURE_AND_IMAGE
        if (justRanPureQueryTool) return ObservationTier.STATUS_ONLY
        if (screenChangedSinceLastAction == false) return ObservationTier.STRUCTURE_AND_IMAGE
        if (selfAppForeground) return ObservationTier.STATUS_ONLY
        if (elementCount == 0 || imageOrCanvasHeavy || labeledElementCount < MIN_TEXT_SUFFICIENT_ELEMENTS) {
            return ObservationTier.STRUCTURE_AND_IMAGE
        }
        if (enteredNewPackage) return ObservationTier.STRUCTURE_AND_IMAGE
        return ObservationTier.STRUCTURE_ONLY
    }
}
