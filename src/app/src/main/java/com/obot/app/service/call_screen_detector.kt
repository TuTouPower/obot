package com.obot.app.service

import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo
import com.obot.app.agent.NormalizedRect

private const val CALL_BANNER_PAD_NORM = 12

internal object CallScreenDetector {
    private const val MAX_BUTTON_LABEL_LEN = 16
    private const val BANNER_MAX_TOP_RATIO = 0.35
    private const val BANNER_MAX_HEIGHT_RATIO = 0.45
    private const val BANNER_MAX_BOTTOM_RATIO = 0.50

    private val INCALL_PACKAGES = setOf(
        "com.android.incallui",
        "com.android.server.telecom",
        "com.meizu.incallui",
        "com.google.android.incallui",
        "com.samsung.android.incallui",
        "com.miui.incallui",
        "com.huawei.incallui",
        "com.coloros.incallui",
        "com.vivo.incallui",
        "com.oneplus.incallui",
    )

    private val ANSWER_CALL_KEYWORDS = listOf(
        "接听", "语音接听", "视频接听", "滑动接听", "answer", "accept call",
    )

    private val DECLINE_CALL_KEYWORDS = listOf(
        "挂断", "拒接", "挂机", "拒绝", "decline", "reject", "hang up", "end call",
    )

    private val INCOMING_CALL_PHRASES = listOf(
        "邀请你进行语音通话", "邀请你进行视频通话", "邀请你语音通话", "邀请你视频通话",
        "语音来电", "视频来电", "来电响铃", "滑动接听",
        "incoming call", "incoming voice call", "incoming video call",
    )

    private val CALL_NOUNS = listOf("来电", "通话", "call")
    private val DIALER_ACTIVE_CUES = listOf("来电中", "正在呼入", "正在呼叫", "语音来电", "视频来电")

    fun isIncomingCallScreen(active: ObservedWindow?): Boolean {
        if (active == null) return false
        val pkg = active.packageName.trim().lowercase()
        if (pkg in INCALL_PACKAGES || pkg.endsWith(".incallui")) return true

        val signals = inspectCallSignals(active.nodes)
        if (isDialerPackage(pkg)) {
            val hasDialerCue = active.nodes.any { node ->
                DIALER_ACTIVE_CUES.any { node.label.contains(it) }
            }
            return signals.hasAnswer || signals.hasIncomingPhrase || hasDialerCue
        }
        return (signals.hasAnswer && signals.hasDecline) || signals.hasIncomingPhrase
    }

    fun detectCallBannerRegions(
        windows: List<ObservedWindow>,
        active: ObservedWindow?,
        screenWidth: Int,
        screenHeight: Int,
    ): List<NormalizedRect> {
        if (screenWidth <= 0 || screenHeight <= 0) return emptyList()
        return windows.mapNotNull { window ->
            extractBannerRegion(window, active, screenWidth, screenHeight)
        }
    }

    private fun extractBannerRegion(
        window: ObservedWindow,
        active: ObservedWindow?,
        screenWidth: Int,
        screenHeight: Int,
    ): NormalizedRect? {
        if (window === active && isFullScreenWindow(window, screenWidth, screenHeight)) return null
        val maxTopPx = (screenHeight * BANNER_MAX_TOP_RATIO).toInt()
        val maxHeightPx = (screenHeight * BANNER_MAX_HEIGHT_RATIO).toInt()
        val maxBottomPx = (screenHeight * BANNER_MAX_BOTTOM_RATIO).toInt()
        if (!isCandidateOverlayWindow(window, maxTopPx, screenWidth, screenHeight)) return null

        val topNodes = filterTopBannerNodes(window.nodes, maxHeightPx, maxBottomPx)
        if (topNodes.isEmpty() || !matchesCallBanner(window.packageName, topNodes)) return null

        val rawRect = resolveBannerRect(window, topNodes, maxTopPx, maxHeightPx) ?: return null
        val norm = boundsToNormalizedRect(rawRect, screenWidth, screenHeight) ?: return null
        return padNormalizedRect(norm, CALL_BANNER_PAD_NORM)
    }

    private fun isCandidateOverlayWindow(
        window: ObservedWindow,
        maxTopPx: Int,
        screenWidth: Int,
        screenHeight: Int,
    ): Boolean = window.type == AccessibilityWindowInfo.TYPE_SYSTEM ||
        !window.isActive ||
        (!isFullScreenWindow(window, screenWidth, screenHeight) && window.bounds.top < maxTopPx)

    private fun filterTopBannerNodes(
        nodes: List<ObservedNode>,
        maxHeightPx: Int,
        maxBottomPx: Int,
    ): List<ObservedNode> = nodes.filter { node ->
        node.bounds.isEmpty ||
            (node.bounds.top < maxHeightPx &&
                node.bounds.bottom <= maxBottomPx &&
                node.bounds.height() <= maxHeightPx)
    }

    private fun matchesCallBanner(packageName: String, topNodes: List<ObservedNode>): Boolean {
        val signals = inspectCallSignals(topNodes)
        if ((signals.hasAnswer && signals.hasDecline) || signals.hasIncomingPhrase) return true
        if (!signals.hasAnswer && !signals.hasDecline) return false
        val pkg = packageName.trim().lowercase()
        return signals.hasCallNoun ||
            pkg in INCALL_PACKAGES ||
            pkg.contains("incallui") ||
            pkg.contains("dialer") ||
            pkg.contains("systemui")
    }

    private fun resolveBannerRect(
        window: ObservedWindow,
        topNodes: List<ObservedNode>,
        maxTopPx: Int,
        maxHeightPx: Int,
    ): Rect? {
        if (!window.bounds.isEmpty && window.bounds.height() <= maxHeightPx && window.bounds.top < maxTopPx) {
            return window.bounds
        }
        return unionRect(topNodes.map { it.bounds }.filter { !it.isEmpty })
    }

    private fun padNormalizedRect(rect: NormalizedRect, pad: Int): NormalizedRect = NormalizedRect(
        left = (rect.left - pad).coerceIn(0, 1000),
        top = (rect.top - pad).coerceIn(0, 1000),
        right = (rect.right + pad).coerceIn(0, 1000),
        bottom = (rect.bottom + pad).coerceIn(0, 1000),
    )

    private fun isDialerPackage(pkg: String): Boolean =
        pkg.contains("dialer") || pkg.contains("telecom") || pkg.contains("phone")

    private data class CallSignals(
        val hasAnswer: Boolean,
        val hasDecline: Boolean,
        val hasIncomingPhrase: Boolean,
        val hasCallNoun: Boolean,
    )

    private fun inspectCallSignals(nodes: List<ObservedNode>): CallSignals {
        var hasAnswer = false
        var hasDecline = false
        var hasIncomingPhrase = false
        var hasCallNoun = false
        for (node in nodes) {
            val lower = node.label.trim().lowercase()
            val idTail = node.viewId.substringAfterLast('/').lowercase()
            if (isShortAnswerLabel(lower) || isAnswerViewId(idTail)) hasAnswer = true
            if (isShortDeclineLabel(lower) || isDeclineViewId(idTail)) hasDecline = true
            if (INCOMING_CALL_PHRASES.any { lower.contains(it) }) hasIncomingPhrase = true
            if (CALL_NOUNS.any { lower.contains(it) }) hasCallNoun = true
        }
        return CallSignals(hasAnswer, hasDecline, hasIncomingPhrase, hasCallNoun)
    }

    private fun isShortAnswerLabel(lower: String): Boolean =
        lower.isNotEmpty() && lower.length <= MAX_BUTTON_LABEL_LEN &&
            ANSWER_CALL_KEYWORDS.any { lower.contains(it) }

    private fun isShortDeclineLabel(lower: String): Boolean =
        lower.isNotEmpty() && lower.length <= MAX_BUTTON_LABEL_LEN &&
            DECLINE_CALL_KEYWORDS.any { lower.contains(it) }

    private fun isAnswerViewId(idTail: String): Boolean =
        idTail.contains("answer") || idTail.contains("accept_call")

    private fun isDeclineViewId(idTail: String): Boolean =
        idTail.contains("decline") || idTail.contains("reject_call") || idTail.contains("hangup")

    private fun isFullScreenWindow(window: ObservedWindow, screenWidth: Int, screenHeight: Int): Boolean {
        if (window.bounds.isEmpty) return window.isActive
        return window.bounds.height() >= (screenHeight * 0.75).toInt() &&
            window.bounds.width() >= (screenWidth * 0.75).toInt()
    }

    private fun unionRect(rects: List<Rect>): Rect? {
        if (rects.isEmpty()) return null
        val union = Rect(rects.first())
        for (i in 1 until rects.size) {
            union.union(rects[i])
        }
        return union
    }
}
