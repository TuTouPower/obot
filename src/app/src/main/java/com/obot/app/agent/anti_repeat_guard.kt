package com.obot.app.agent

/** 动作回读结果四档分类器（t059 AC-002）。 */
internal object StepOutcomeClassifier {
    private val UNEXPECTED_AD_PACKAGES = setOf(
        "com.android.browser", "com.UCMobile", "com.tencent.mtt", "com.baidu.searchbox",
    )
    private val AD_PAGE_KEYWORDS = listOf("广告落地页", "立即下载", "下载应用", "广告详情")
    private val LOADING_KEYWORDS = listOf("正在加载", "加载中", "请稍候", "努力加载", "loading...")

    fun classify(
        action: AgentAction?,
        beforePkg: String,
        afterPkg: String,
        afterObs: IndexedObservation?,
        diff: ObservationDiff,
        textInputUnverified: Boolean = false,
    ): StepOutcomeTier {
        if (textInputUnverified) return StepOutcomeTier.NO_CHANGE
        if (action is AgentAction.Wait) {
            return if (diff.hasStructuralChange) StepOutcomeTier.PROGRESSED else StepOutcomeTier.UNCERTAIN
        }
        val pkgSwitched = beforePkg.isNotBlank() && afterPkg.isNotBlank() && beforePkg != afterPkg
        val intentionalSwitch = action is AgentAction.Launch || action == AgentAction.Home || action == AgentAction.Back
        if (pkgSwitched && !intentionalSwitch) {
            if (AgentPackages.isSelfPackage(afterPkg) || afterPkg in UNEXPECTED_AD_PACKAGES || hasAdIndicators(afterObs)) {
                return StepOutcomeTier.WRONG_PAGE
            }
        }
        if (hasAdIndicators(afterObs) && action !is AgentAction.Launch) {
            return StepOutcomeTier.WRONG_PAGE
        }
        if (diff.kind == StructuralChangeKind.NO_STRUCTURAL_CHANGE || !diff.effectiveChanged || diff.swipeBoundarySuspected) {
            return StepOutcomeTier.NO_CHANGE
        }
        if (diff.kind == StructuralChangeKind.EMPTY_TREE_VISUAL_FALLBACK || isTransientLoadingOnly(afterObs)) {
            return StepOutcomeTier.UNCERTAIN
        }
        return StepOutcomeTier.PROGRESSED
    }

    private fun hasAdIndicators(obs: IndexedObservation?): Boolean =
        obs?.elements?.any { e -> e.label.isNotBlank() && AD_PAGE_KEYWORDS.any { e.label.contains(it, true) } } == true

    private fun isTransientLoadingOnly(obs: IndexedObservation?): Boolean {
        val labeled = obs?.elements?.filter { !it.password && it.label.isNotBlank() } ?: return false
        return labeled.size in 1..4 && labeled.any { e -> LOADING_KEYWORDS.any { e.label.contains(it, true) } }
    }
}

internal data class AvoidIntercept(
    val signatureKey: String,
    val displayRule: String,
    val switchGuidance: String,
)

/** 代码级防重复黑名单（AvoidGuard，t059 AC-002）。 */
internal class AvoidGuard(
    private val windowSize: Int = REPEAT_WINDOW_SIZE,
    private val repeatThreshold: Int = REPEAT_THRESHOLD,
    private val maxConsecutiveWaits: Int = MAX_CONSECUTIVE_WAITS,
) {
    private data class AttemptRecord(
        val family: String,
        val signatureKey: String,
        val displayTarget: String,
        val outcome: StepOutcomeTier,
        val progressedSwipe: Boolean,
    )

    private data class ActiveAvoidEntry(
        val signatureKey: String,
        val family: String,
        val displayTarget: String,
        val scopedPkg: String,
        val globalRepeat: Boolean,
        val guidance: String,
    )

    private val recentAttempts = ArrayDeque<AttemptRecord>()
    private val activeRules = LinkedHashMap<String, ActiveAvoidEntry>()
    private var consecutiveWaits = 0
    private var lastKnownPkg: String = ""

    fun activeAvoidPrompts(currentPkg: String): List<String> = buildList {
        for (entry in activeRules.values) {
            if (entry.globalRepeat || entry.scopedPkg.isBlank() || entry.scopedPkg == currentPkg) {
                add("禁止重复 ${entry.displayTarget}（${entry.guidance}）")
            }
        }
        if (consecutiveWaits >= maxConsecutiveWaits) {
            add("禁止继续输出 wait（已连续等待 $consecutiveWaits 次，请直接执行点击/滑动/返回）")
        }
    }

    fun evaluateBeforeExecute(
        rawAction: AgentAction,
        resolvedAction: AgentAction,
        currentPkg: String,
    ): AvoidIntercept? {
        if (rawAction is AgentAction.Wait || resolvedAction is AgentAction.Wait) {
            if (consecutiveWaits >= maxConsecutiveWaits) {
                return AvoidIntercept(
                    signatureKey = "wait",
                    displayRule = "连续纯等待已达上限（$maxConsecutiveWaits 次）",
                    switchGuidance = "已硬拦截连续第 ${consecutiveWaits + 1} 次 wait：请直接基于当前画面执行点击、短滑或返回动作",
                )
            }
            return null
        }
        for ((sigKey, _) in candidateSignatureKeys(rawAction, resolvedAction)) {
            val hit = activeRules[sigKey] ?: continue
            if (hit.globalRepeat || hit.scopedPkg.isBlank() || hit.scopedPkg == currentPkg) {
                return AvoidIntercept(
                    signatureKey = hit.signatureKey,
                    displayRule = hit.displayTarget,
                    switchGuidance = "已硬拦截重复无效动作 ${hit.displayTarget}：${hit.guidance}",
                )
            }
        }
        return null
    }

    fun recordStepOutcome(
        rawAction: AgentAction,
        resolvedAction: AgentAction,
        currentPkg: String,
        outcome: StepOutcomeTier,
    ) {
        if (rawAction is AgentAction.Wait || resolvedAction is AgentAction.Wait) {
            consecutiveWaits++
            return
        }
        consecutiveWaits = 0

        if (outcome == StepOutcomeTier.PROGRESSED && currentPkg.isNotBlank()) {
            val toRemove = activeRules.values
                .filter { !it.globalRepeat && it.scopedPkg == lastKnownPkg }
                .map { it.signatureKey }
            toRemove.forEach { activeRules.remove(it) }
        }
        lastKnownPkg = currentPkg

        val family = actionFamilyOf(rawAction, resolvedAction)
        val keys = candidateSignatureKeys(rawAction, resolvedAction)
        val primaryKey = keys.first().first
        val displayTarget = keys.first().second
        val isProgressedSwipe = family == "swipe" && outcome == StepOutcomeTier.PROGRESSED

        recentAttempts.addLast(AttemptRecord(family, primaryKey, displayTarget, outcome, isProgressedSwipe))
        while (recentAttempts.size > windowSize) recentAttempts.removeFirst()

        val guidance = buildSwitchGuidance(family, rawAction)
        val activateForNoChange = when {
            outcome != StepOutcomeTier.NO_CHANGE || family == "type" -> false
            family == "swipe" -> recentAttempts.count {
                it.family == "swipe" && it.signatureKey == primaryKey && it.outcome == StepOutcomeTier.NO_CHANGE
            } >= SWIPE_NO_CHANGE_THRESHOLD
            else -> true
        }
        if (activateForNoChange) {
            for ((k, disp) in keys) {
                activeRules[k] = ActiveAvoidEntry(k, family, disp, currentPkg, false, guidance)
            }
        }
        if (!isProgressedSwipe) {
            val sameCountInWindow = recentAttempts.count { !it.progressedSwipe && it.signatureKey == primaryKey }
            if (sameCountInWindow >= repeatThreshold) {
                for ((k, disp) in keys) {
                    activeRules[k] = ActiveAvoidEntry(k, family, disp, currentPkg, true, guidance)
                }
            }
        }
    }

    private fun actionFamilyOf(raw: AgentAction, resolved: AgentAction): String = when {
        raw is AgentAction.TapElement || raw is AgentAction.Tap || resolved is AgentAction.Tap -> "tap"
        raw is AgentAction.LongPress || resolved is AgentAction.LongPress -> "long_press"
        raw is AgentAction.Swipe || resolved is AgentAction.Swipe -> "swipe"
        raw is AgentAction.Back || resolved is AgentAction.Back -> "back"
        raw is AgentAction.Type || resolved is AgentAction.Type -> "type"
        raw is AgentAction.Launch || resolved is AgentAction.Launch -> "launch"
        else -> "other"
    }

    private fun candidateSignatureKeys(raw: AgentAction, resolved: AgentAction): List<Pair<String, String>> {
        val result = mutableListOf<Pair<String, String>>()
        when (raw) {
            is AgentAction.TapElement -> result += "tap:target:${ElementTargetResolver.foldText(raw.target)}" to "点击「${raw.target.take(20)}」"
            is AgentAction.LongPress -> raw.target?.trim()?.takeIf { it.isNotEmpty() }?.let {
                result += "hold:target:${ElementTargetResolver.foldText(it)}" to "长按「${it.take(20)}」"
            }
            else -> Unit
        }
        when (resolved) {
            is AgentAction.Tap -> {
                val disp = if (result.isNotEmpty()) result.first().second else "tap(${resolved.x},${resolved.y})"
                result += "tap:coord:${resolved.x / COORD_BUCKET_SIZE},${resolved.y / COORD_BUCKET_SIZE}" to disp
            }
            is AgentAction.LongPress -> {
                val disp = if (result.isNotEmpty()) result.first().second else "long_press(${resolved.x},${resolved.y})"
                result += "hold:coord:${resolved.x / COORD_BUCKET_SIZE},${resolved.y / COORD_BUCKET_SIZE}" to disp
            }
            is AgentAction.Swipe -> {
                val rawSwipe = raw as? AgentAction.Swipe
                val dir = rawSwipe?.semanticDirection?.wireValue ?: inferDirection(resolved)
                val mag = rawSwipe?.semanticMagnitude?.wireValue ?: inferMagnitude(resolved)
                val scope = normalizeSwipeContainer(rawSwipe?.containerTarget)?.let { ":$it" }.orEmpty()
                result += "swipe:$dir:$mag$scope" to "swipe($dir,$mag${scope.replace(':', ' ')})"
            }
            AgentAction.Back -> result += "nav:back" to "back(系统返回)"
            is AgentAction.Type -> {
                val tgt = resolved.target ?: "focused"
                result += "type:${ElementTargetResolver.foldText(tgt)}:${resolved.text.take(16)}:c=${resolved.clearFirst}:s=${resolved.submit}" to "type(${resolved.text.take(16)})"
            }
            is AgentAction.Launch -> result += "launch:${resolved.packageName.lowercase()}" to "launch(${resolved.packageName})"
            else -> result += "other:${ActionChaining.formatAction(resolved)}" to ActionChaining.formatAction(resolved)
        }
        return result.distinctBy { it.first }
    }

    private fun inferDirection(swipe: AgentAction.Swipe): String {
        val dx = swipe.x2 - swipe.x1
        val dy = swipe.y2 - swipe.y1
        return if (kotlin.math.abs(dy) >= kotlin.math.abs(dx)) {
            if (dy < 0) "up" else "down"
        } else {
            if (dx < 0) "left" else "right"
        }
    }

    private fun inferMagnitude(swipe: AgentAction.Swipe): String {
        val span = maxOf(kotlin.math.abs(swipe.x2 - swipe.x1), kotlin.math.abs(swipe.y2 - swipe.y1))
        return if (span >= SWIPE_LONG_SPAN_THRESHOLD) SwipeMagnitude.LONG.wireValue else SwipeMagnitude.SHORT.wireValue
    }

    private fun normalizeSwipeContainer(target: String?): String? {
        val trimmed = target?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.equals("full", ignoreCase = true) || trimmed.equals("content", ignoreCase = true)) {
            return null
        }
        return ElementTargetResolver.foldText(trimmed)
    }

    private fun buildSwitchGuidance(family: String, raw: AgentAction): String = when (family) {
        "tap", "long_press" -> "请切换动作族：勿再点同一文字/坐标，改点外层卡片容器中部、先短滑调整视口或检查遮挡弹窗"
        "back" -> "系统返回键未生效，请切换动作族：改点界面顶栏左上角「返回 / × / 关闭」控件，或用 home/launch 切换"
        "swipe" -> "同向滑动未推进列表，请停止同向盲滑：改切换滑动幅度（short/long）、指定可滚动容器 @编号、反向滑动或直接点击可见条目"
        "type" -> "文字输入未生效，请先点击输入框确认聚焦或启用 clear_first:true 重填"
        else -> "该动作未产生推进，请更换目标控件或切换动作类型(${ActionChaining.formatAction(raw)})"
    }

    companion object {
        const val REPEAT_WINDOW_SIZE = 4
        const val REPEAT_THRESHOLD = 3
        const val SWIPE_NO_CHANGE_THRESHOLD = 2
        const val MAX_CONSECUTIVE_WAITS = 2
        private const val COORD_BUCKET_SIZE = 45
        private const val SWIPE_LONG_SPAN_THRESHOLD = 500
    }
}
