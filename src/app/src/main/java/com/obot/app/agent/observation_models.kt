package com.obot.app.agent

import java.security.MessageDigest
import java.util.Locale

internal enum class ScreenZone(val title: String) {
    TOP_BAR("顶栏"),
    CONTENT("内容区"),
    BOTTOM_BAR("底栏"),
}

internal enum class HorizontalPosition(val label: String) {
    LEFT("左"), CENTER("中"), RIGHT("右");

    companion object {
        fun fromScreenX(x: Int): HorizontalPosition = when {
            x < 333 -> LEFT
            x > 667 -> RIGHT
            else -> CENTER
        }
    }
}

internal data class IndexedElement(
    val ref: String,
    val index: Int,
    val zone: ScreenZone,
    val role: String,
    val label: String,
    val viewId: String = "",
    val centerX: Int,
    val centerY: Int,
    val bounds: NormalizedRect,
    val clickable: Boolean,
    val editable: Boolean,
    val password: Boolean,
    val enabled: Boolean = true,
    val focused: Boolean = false,
    val checked: Boolean = false,
    val selected: Boolean = false,
    val fromOverlayWindow: Boolean = false,
    val scrollable: Boolean = false,
    val horizontalPosition: HorizontalPosition? = null,
) {
    fun nonDefaultStates(): List<String> = buildList {
        horizontalPosition?.let { add(it.label) }
        if (fromOverlayWindow) add("弹窗")
        if (scrollable) add("可滚")
        if (!enabled) add("禁用")
        if (focused) add("已聚焦")
        if (checked) add("已勾选")
        if (selected) add("已选中")
    }

    fun formatCompactLine(maxLabelChars: Int = 36): String {
        val safeText = if (password) {
            "***"
        } else {
            label.replace('\n', ' ').trim().take(maxLabelChars)
        }
        val shortId = viewId.substringAfterLast('/').trim()
        val display = when {
            password -> "***"
            safeText.isNotEmpty() -> safeText
            shortId.isNotEmpty() -> "#$shortId"
            else -> ""
        }
        val badges = nonDefaultStates()
        val stateSuffix = if (badges.isEmpty()) "" else " [${badges.joinToString(",")}]"
        return "$ref $role:$display($centerX,$centerY)$stateSuffix"
    }

    companion object {
        fun synthetic(target: String, x: Int, y: Int): IndexedElement = IndexedElement(
            ref = "@0",
            index = 0,
            zone = ScreenZone.CONTENT,
            role = "可点",
            label = target,
            centerX = x,
            centerY = y,
            bounds = NormalizedRect(
                left = (x - 10).coerceAtLeast(0),
                top = (y - 10).coerceAtLeast(0),
                right = (x + 10).coerceAtMost(1000),
                bottom = (y + 10).coerceAtMost(1000),
            ),
            clickable = true,
            editable = false,
            password = false,
        )
    }
}

internal data class IndexedObservation(
    val foregroundPackage: String,
    val windowCount: Int = 1,
    val overlayWindowPresent: Boolean = false,
    val imeVisible: Boolean = false,
    val elements: List<IndexedElement> = emptyList(),
    val formattedText: String = "",
    val shownCount: Int = elements.size,
    val omittedCount: Int = 0,
    val imageOrCanvasHeavy: Boolean = false,
    val unlabeledInteractiveCount: Int = 0,
    val hasScrollableContainer: Boolean = false,
) {
    fun hasScrollableArea(): Boolean = hasScrollableContainer || elements.any { it.scrollable }

    fun contentSignature(maxElements: Int = 48): String =
        foregroundPackage + "|" + elements.take(maxElements).joinToString("\n") { it.formatCompactLine() }

    /**
     * 摘要覆盖全部编号与目标属性，客户端持有的观察可在执行前同当屏结构树比对。
     */
    fun referenceSignature(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update("${bytes.size}:".toByteArray(Charsets.US_ASCII))
            digest.update(bytes)
        }
        add(foregroundPackage)
        for (element in elements) {
            add(element.copy(label = "", viewId = "").toString())
            add(if (element.password) "" else element.label)
            add(element.viewId)
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    fun windowSummary(): String = buildString {
        append("活动应用窗")
        if (overlayWindowPresent) {
            append("+顶层弹窗/抽屉(共").append(windowCount).append("窗)")
        }
        if (imeVisible) {
            append("，输入法已弹出(已滤除键盘噪声)")
        }
    }

}

/** `@编号` 陈旧判定：客户端看到的签名与当屏最新结构树不一致时不得复用旧编号。 */
internal object ElementRefSignature {
    fun isStale(query: String, expectedSignature: String?, liveSignature: String): Boolean =
        query.trim().startsWith("@") && expectedSignature != liveSignature
}

internal sealed class TargetResolution {
    data class Matched(
        val element: IndexedElement,
        val centerX: Int = element.centerX,
        val centerY: Int = element.centerY,
        val matchedBy: String,
    ) : TargetResolution()

    data class NotFound(
        val query: String,
        val candidates: List<IndexedElement>,
        val diagnosticHint: String,
    ) : TargetResolution()

    data class Ambiguous(val query: String, val candidates: List<IndexedElement>) : TargetResolution() {
        fun candidateDescriptions(): List<String> = candidates.map { element ->
            val position = element.horizontalPosition ?: HorizontalPosition.fromScreenX(element.centerX)
            "${element.ref} ${element.zone.title}${position.label} (${element.centerX},${element.centerY})"
        }
    }
}

internal object ElementTargetResolver {
    private val REF_REGEX = Regex("""^@(\d+)(?:\s.*)?$""")

    /** 大小写、空白与全角半角统一折叠，用于容错匹配与相近候选打分。 */
    fun foldText(input: String): String {
        if (input.isEmpty()) return ""
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when {
                ch == '\u3000' || ch.isWhitespace() -> continue
                ch in '\uFF01'..'\uFF5E' -> sb.append((ch.code - 0xFEE0).toChar())
                ch == '￥' -> sb.append('¥')
                ch == '【' -> sb.append('[')
                ch == '】' -> sb.append(']')
                ch == '“' || ch == '”' -> sb.append('"')
                ch == '‘' || ch == '’' -> sb.append('\'')
                else -> sb.append(ch)
            }
        }
        return sb.toString().lowercase(Locale.ROOT)
    }

    fun resolve(
        target: String,
        elements: List<IndexedElement>,
        allowPasswordFields: Boolean = false,
        requireInteractive: Boolean = false,
    ): TargetResolution {
        val query = target.trim()
        val usable = elements.filter {
            (allowPasswordFields || !it.password) && it.enabled &&
                (!requireInteractive || it.clickable || it.editable)
        }
        val interactive = usable.filter { it.clickable || it.editable }
        if (query.isEmpty()) {
            val top = interactive.take(MAX_CANDIDATES)
            return TargetResolution.NotFound(
                query = "",
                candidates = top,
                diagnosticHint = formatCandidateHint("空目标", top),
            )
        }

        REF_REGEX.matchEntire(query)?.let { m ->
            val refNum = m.groupValues[1].toIntOrNull()
            val byRef = if (refNum != null) elements.firstOrNull { it.index == refNum } else null
            if (byRef != null && byRef in usable) {
                return TargetResolution.Matched(byRef, byRef.centerX, byRef.centerY, matchedBy = "ref")
            }
            val top = interactive.take(MAX_CANDIDATES)
            val rangeNote = if (elements.isEmpty()) {
                "当前画面无编号控件"
            } else {
                "当前画面有效编号范围为 @1..@${elements.maxOf { it.index }}"
            }
            val reason = when {
                byRef == null -> "未找到编号 $query（$rangeNote）"
                byRef.password -> "编号 $query 为密码框，禁止自动点击或读取"
                else -> "编号 $query 当前不可交互"
            }
            return TargetResolution.NotFound(
                query = query,
                candidates = top,
                diagnosticHint = "$reason；${formatCandidateHint(query, top)}",
            )
        }

        val foldedQuery = foldText(query)
        if (requireInteractive && foldedQuery.isNotEmpty()) {
            val matches = interactive.mapNotNull { element ->
                val label = foldText(element.label)
                val method = when {
                    element.label == query || matchesViewIdExact(element.viewId, query) -> "exact"
                    label == foldedQuery || matchesViewIdFolded(element.viewId, foldedQuery) -> "folded"
                    foldedQuery.length >= MIN_PREFIX_QUERY_CHARS && stripStateSuffix(label) == foldedQuery -> "suffix"
                    isUniquePrefixCandidate(label, foldedQuery) -> "prefix"
                    else -> return@mapNotNull null
                }
                TargetResolution.Matched(element, matchedBy = method)
            }.distinctBy { it.element.index }
            if (matches.size > 1) return TargetResolution.Ambiguous(query, matches.map { it.element })
            matches.singleOrNull()?.let { return it }
        }
        val matchingLabels = interactive.filter { foldText(it.label) == foldedQuery }
        if (matchingLabels.size > 1) return TargetResolution.Ambiguous(query, matchingLabels)

        // 2) 文本或 viewId 精确匹配
        val exactMatch = interactive.firstOrNull { it.label == query }
            ?: usable.firstOrNull { it.label == query }
            ?: interactive.firstOrNull { matchesViewIdExact(it.viewId, query) }
            ?: usable.firstOrNull { matchesViewIdExact(it.viewId, query) }
        if (exactMatch != null) {
            return TargetResolution.Matched(exactMatch, exactMatch.centerX, exactMatch.centerY, matchedBy = "exact")
        }

        // 3) 大小写、空白与全角半角折叠后的等值匹配
        if (foldedQuery.isNotEmpty()) {
            val foldedMatch = matchingLabels.firstOrNull()
                ?: usable.firstOrNull { foldText(it.label) == foldedQuery }
                ?: interactive.firstOrNull { matchesViewIdFolded(it.viewId, foldedQuery) }
                ?: usable.firstOrNull { matchesViewIdFolded(it.viewId, foldedQuery) }
            if (foldedMatch != null) {
                return TargetResolution.Matched(foldedMatch, foldedMatch.centerX, foldedMatch.centerY, matchedBy = "folded")
            }

            // 3b) 剥离标准无障碍状态词缀后等值匹配（如「价格最低，未选中」←→「价格最低」）。
            // 同一屏有多个剥离后同值控件时按歧义处理，绝不默认点击首项。
            if (foldedQuery.length >= MIN_PREFIX_QUERY_CHARS) {
                val suffixMatches = interactive.filter { el ->
                    stripStateSuffix(foldText(el.label)) == foldedQuery
                }
                if (suffixMatches.size > 1) return TargetResolution.Ambiguous(query, suffixMatches)
                suffixMatches.firstOrNull()?.let { el ->
                    return TargetResolution.Matched(el, el.centerX, el.centerY, matchedBy = "suffix")
                }

                // 3c) 有界唯一前缀匹配：仅「标签以查询开头」，长度 ≥2，且排除否定/反义前缀误命中
                // （查询「选中」不得命中「未选中」）；候选 ≥2 时同样按歧义返回。
                val prefixMatches = interactive.filter { el -> isUniquePrefixCandidate(foldText(el.label), foldedQuery) }
                if (prefixMatches.size > 1) return TargetResolution.Ambiguous(query, prefixMatches)
                prefixMatches.firstOrNull()?.let { el ->
                    return TargetResolution.Matched(el, el.centerX, el.centerY, matchedBy = "prefix")
                }
            }
        }

        // 4) 精确与折叠等值均未命中：计算折叠后相似度并返回最相近候选提示供模型用 @编号 纠偏
        val ranked = usable
            .map { el -> el to similarityScore(foldedQuery, el) }
            .filter { (_, score) -> score >= MIN_FUZZY_SCORE }
            .sortedByDescending { (_, score) -> score }
            .take(MAX_CANDIDATES)
            .map { (el, _) -> el }
        val candidates = ranked.ifEmpty { interactive.take(MAX_CANDIDATES) }
        return TargetResolution.NotFound(
            query = query,
            candidates = candidates,
            diagnosticHint = formatCandidateHint(query, candidates),
        )
    }

    /** 标准无障碍状态词缀：出现在标签尾部时剥离后再做等值比较。 */
    private val STATE_SUFFIXES = setOf(
        "未选中", "已选中", "已勾选", "未勾选", "已展开", "已折叠", "已禁用", "已启用",
        "可点击", "按钮", "复选框", "单选框", "开关", "选项", "当前", "已激活", "已锁定",
        "已聚焦", "已开启", "已关闭",
    )
    private val STATE_INDEX_SEGMENT = Regex("""^第\d+项$""")

    /** 剥离标签尾部逗号分隔的标准状态词缀；全部剥离后为空时保持原文，避免空查询误命中。 */
    internal fun stripStateSuffix(foldedLabel: String): String {
        if (foldedLabel.isEmpty()) return foldedLabel
        val segments = foldedLabel.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (segments.size <= 1) return foldedLabel
        var end = segments.size
        while (end > 1) {
            val last = segments[end - 1]
            if (last in STATE_SUFFIXES || STATE_INDEX_SEGMENT.matches(last)) end-- else break
        }
        return segments.subList(0, end).joinToString(",")
    }

    /**
     * 有界唯一前缀候选：标签以查询开头、查询长度 ≥2，且排除否定/反义前缀误命中。
     * 标签以「未」「不」开头而查询没有同一否定前缀时（如查询「选中」对标签「未选中」）不算命中。
     */
    private fun isUniquePrefixCandidate(foldedLabel: String, foldedQuery: String): Boolean {
        if (foldedQuery.length < MIN_PREFIX_QUERY_CHARS) return false
        if (foldedLabel.length <= foldedQuery.length) return false
        if (!foldedLabel.startsWith(foldedQuery)) return false
        if (foldedLabel.startsWith("未") && !foldedQuery.startsWith("未")) return false
        if (foldedLabel.startsWith("不") && !foldedQuery.startsWith("不")) return false
        return true
    }

    private fun matchesViewIdExact(viewId: String, query: String): Boolean {
        if (viewId.isBlank()) return false
        return viewId == query || viewId.endsWith("/$query")
    }

    private fun matchesViewIdFolded(viewId: String, foldedQuery: String): Boolean {
        if (viewId.isBlank()) return false
        val shortId = viewId.substringAfterLast('/')
        return foldText(viewId) == foldedQuery || foldText(shortId) == foldedQuery
    }

    private fun similarityScore(foldedQuery: String, el: IndexedElement): Double {
        if (foldedQuery.isEmpty()) return 0.0
        val foldedLabel = foldText(el.label)
        val foldedId = foldText(el.viewId.substringAfterLast('/'))
        val base = maxOf(
            stringSimilarity(foldedQuery, foldedLabel),
            stringSimilarity(foldedQuery, foldedId) * 0.9,
        )
        val interactiveBonus = if (base > 0.0 && (el.clickable || el.editable)) 0.05 else 0.0
        return (base + interactiveBonus).coerceAtMost(1.0)
    }

    private fun stringSimilarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        val minLen = minOf(a.length, b.length).toDouble()
        val maxLen = maxOf(a.length, b.length).toDouble()
        if (b.contains(a) || a.contains(b)) {
            return 0.65 + 0.30 * (minLen / maxLen)
        }
        val biScore = diceCoefficient(ngrams(a, 2), ngrams(b, 2))
        val uniScore = diceCoefficient(ngrams(a, 1), ngrams(b, 1))
        return if (a.length >= 2 && b.length >= 2) {
            biScore * 0.65 + uniScore * 0.35
        } else {
            uniScore
        }
    }

    private fun ngrams(s: String, n: Int): List<String> {
        if (s.length < n) return listOf(s)
        return (0..s.length - n).map { idx -> s.substring(idx, idx + n) }
    }

    private fun diceCoefficient(a: List<String>, b: List<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val counts = mutableMapOf<String, Int>()
        for (token in b) {
            counts[token] = (counts[token] ?: 0) + 1
        }
        var overlap = 0
        for (token in a) {
            val remaining = counts[token] ?: 0
            if (remaining > 0) {
                overlap++
                counts[token] = remaining - 1
            }
        }
        return (2.0 * overlap) / (a.size + b.size).toDouble()
    }

    private fun formatCandidateHint(query: String, candidates: List<IndexedElement>): String {
        if (candidates.isEmpty()) {
            return "未在当前界面控件树找到「$query」，请改用滑动查找或请求附带截图定位"
        }
        val summary = candidates.joinToString("、") { el ->
            "${el.ref} ${el.role}:${el.label}(${el.centerX},${el.centerY})"
        }
        return "未精确匹配控件「$query」，相近候选：$summary；请改用对应 @编号 精准点击"
    }

    private const val MAX_CANDIDATES = 4
    private const val MIN_FUZZY_SCORE = 0.18
    private const val MIN_PREFIX_QUERY_CHARS = 2
}
