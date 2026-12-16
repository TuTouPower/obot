package com.obot.app.agent

/** 终态完成复核结果（t059 AC-003）。 */
internal sealed class FinishVerification {
    object Allow : FinishVerification()
    data class RejectPremature(
        val reason: String,
        val feedbackHint: String,
    ) : FinishVerification()
}

/**
 * 宣告 `finish(success)` 前的轻量终态一致性核对器：
 * - 对 `partial` / `blocked` 诚实非成功结案直接放行；
 * - 对零屏幕操作纯聊天问答与纯只读查询直接放行；
 * - 拦截以下三类盲目报喜：
 *   1. 最近文字输入尚未确认上屏，或输入后未触发提交且当前页仍停在同输入框与提交按钮旁；
 *   2. 紧邻上一步动作实质无变化（`NO_CHANGE`）或被门禁/防重复拦截却直接宣告成功；
 *   3. 屏幕交互后当前活动表单页仍显示明显的输入校验错误提示。
 */
internal object FinishConsistencyVerifier {
    private val FORM_ERROR_KEYWORDS = listOf(
        "格式不正确", "格式错误", "不能为空", "必填项", "请填写", "请输入正确",
        "校验失败", "验证失败", "输入有误", "invalid format", "required field",
    )
    private val SUBMIT_LABELS = setOf(
        "发送", "提交", "确认提交", "搜索", "保存", "保存地址", "确定", "发布",
        "send", "submit", "save",
    )
    private val DRAFT_ONLY_GOAL_HINTS = listOf("不发送", "不要发送", "不提交", "不要提交", "仅输入", "只填")
    private val READ_ONLY_GOAL_HINTS = listOf("浏览", "查看", "看看", "查询", "是什么", "多少", "有没有", "对比", "比价")
    private val EXTREMUM_OR_ALL_GOAL_HINTS = listOf(
        "最便宜", "最低价", "最划算", "最实惠", "最贵", "最高价",
        "所有商品", "全部商品", "全部菜品", "所有菜品", "所有套餐", "全部套餐",
    )
    private val SORT_APPLY_KEYWORDS = listOf("价格", "低价", "从低到高", "从高到低", "升序", "降序", "销量")

    fun isSortOrFilterAction(
        rawAction: AgentAction,
        resolved: SemanticResolution.Resolved,
        snapshot: UiSnapshot,
    ): Boolean {
        val rawLabel = when (rawAction) {
            is AgentAction.TapElement -> rawAction.target
            is AgentAction.LongPress -> rawAction.target.orEmpty()
            else -> ""
        }
        val matchedLabel = resolved.matchedLabel.orEmpty()
        val hitTargetLabel = when (val act = resolved.action) {
            is AgentAction.Tap -> snapshot.clickableTargets
                .filter { it.bounds.contains(act.x, act.y, margin = 4) }
                .minByOrNull { it.bounds.area }
                ?.label.orEmpty()
            else -> ""
        }
        val combined = "$rawLabel $matchedLabel $hitTargetLabel"
        return SORT_APPLY_KEYWORDS.any { kw -> combined.contains(kw, ignoreCase = true) }
    }

    fun verify(
        goal: String,
        finishAction: AgentAction.Finish,
        executedScreenActions: Int,
        hasUnverifiedTextInput: Boolean,
        hasUnsubmittedTypedDraft: Boolean,
        lastStepOutcome: StepOutcomeTier?,
        lastStepWasBlocked: Boolean,
        wasDuplicateSendGuard: Boolean = false,
        lastStepSwipeBoundary: Boolean = false,
        lastStepDigestChanged: Boolean = false,
        currentIndexed: IndexedObservation?,
        currentElements: List<String>,
        executedSwipes: Int = 0,
        hasSortedOrFiltered: Boolean = false,
        lastExecutedAction: AgentAction? = null,
        lastStepVisualProgressed: Boolean = false,
        hasUnconfirmedScroll: Boolean = false,
    ): FinishVerification {
        if (finishAction.finishStatus != FinishStatus.SUCCESS || wasDuplicateSendGuard) {
            return FinishVerification.Allow
        }
        if (executedScreenActions == 0 && !hasUnverifiedTextInput && !lastStepWasBlocked && lastStepOutcome == null) {
            return FinishVerification.Allow
        }

        if (hasUnverifiedTextInput) {
            val msg = "最近一次文字输入回读未确认上屏，不能直接宣告任务成功"
            return FinishVerification.RejectPremature(
                reason = msg,
                feedbackHint = "终态复核未通过：$msg；请先重新聚焦输入框确认文字上屏，或改用 finish(status=\"blocked\"/\"partial\") 如实汇报",
            )
        }

        if (executedScreenActions > 0) {
            detectFormValidationError(currentIndexed, currentElements)?.let { errLabel ->
                val msg = "当前表单页面存在校验错误提示「$errLabel」"
                return FinishVerification.RejectPremature(
                    reason = msg,
                    feedbackHint = "终态复核未通过：$msg；请修正输入后重新提交，或改用 finish(status=\"blocked\"/\"partial\") 如实说明受阻原因",
                )
            }
        }

        if (hasUnsubmittedTypedDraft && !isDraftOnlyGoal(goal) && hasActiveEditableAndSubmitOnScreen(currentIndexed)) {
            val msg = "刚输入的文本尚未点击提交/发送按钮，页面仍停留在待提交表单"
            return FinishVerification.RejectPremature(
                reason = msg,
                feedbackHint = "终态复核未通过：$msg；请先点击提交/发送/搜索完成闭环",
            )
        }

        val actionableBlock = lastStepWasBlocked && !wasDuplicateSendGuard
        val sparseVisualProgressed = lastStepVisualProgressed ||
            (lastStepDigestChanged && (currentIndexed == null || currentIndexed.elements.size <= 2))
        val actionableNoChange = lastStepOutcome == StepOutcomeTier.NO_CHANGE &&
            currentIndexed != null &&
            currentIndexed.elements.isNotEmpty() &&
            !sparseVisualProgressed &&
            !lastStepSwipeBoundary &&
            !isReadOnlyGoal(goal)
        if (actionableBlock || actionableNoChange) {
            val msg = "上一步动作未产生页面推进或已被拦截，尚未观察到完成证据"
            return FinishVerification.RejectPremature(
                reason = msg,
                feedbackHint = "终态复核未通过：$msg；请核对当前界面完成剩余操作，若确实无法继续请输出 finish(status=\"partial\"或\"blocked\")",
            )
        }

        if (executedScreenActions > 0 && isExtremumOrAllGoal(goal) && !hasSortedOrFiltered) {
            checkExtremumPrematureFinish(
                currentIndexed = currentIndexed,
                executedSwipes = executedSwipes,
                lastExecutedAction = lastExecutedAction,
                lastStepOutcome = lastStepOutcome,
                lastStepSwipeBoundary = lastStepSwipeBoundary,
                hasUnconfirmedScroll = hasUnconfirmedScroll,
            )?.let { return it }
        }

        return FinishVerification.Allow
    }

    private fun checkExtremumPrematureFinish(
        currentIndexed: IndexedObservation?,
        executedSwipes: Int,
        lastExecutedAction: AgentAction?,
        lastStepOutcome: StepOutcomeTier?,
        lastStepSwipeBoundary: Boolean,
        hasUnconfirmedScroll: Boolean,
    ): FinishVerification.RejectPremature? {
        val scrollableOrVisualList = currentIndexed?.let { it.hasScrollableArea() || it.imageOrCanvasHeavy } == true
        if (scrollableOrVisualList && executedSwipes == 0) {
            val msg = "当前属于极值/全量检索任务，尚未尝试价格排序或向下滑动确认后续页面内容"
            return FinishVerification.RejectPremature(
                reason = msg,
                feedbackHint = "终态复核未通过：$msg；请先尝试切换价格排序或向下滑动浏览全部条目，若仅需部分结果请改用 finish(status=\"partial\")",
            )
        }
        val midScrollUnconfirmed = hasUnconfirmedScroll ||
            (lastExecutedAction is AgentAction.Swipe && lastStepOutcome == StepOutcomeTier.PROGRESSED && !lastStepSwipeBoundary)
        if (midScrollUnconfirmed) {
            val msg = "上一次滑动仍有新内容推进，列表尚未确认到达真实底部"
            return FinishVerification.RejectPremature(
                reason = msg,
                feedbackHint = "终态复核未通过：$msg；请继续向下滑动直至确认到达底部（或改用价格排序）后再汇总结案",
            )
        }
        return null
    }

    private fun isDraftOnlyGoal(goal: String): Boolean =
        DRAFT_ONLY_GOAL_HINTS.any { hint -> goal.contains(hint) }

    private fun isReadOnlyGoal(goal: String): Boolean =
        READ_ONLY_GOAL_HINTS.any { hint -> goal.contains(hint) }

    private fun isExtremumOrAllGoal(goal: String): Boolean =
        EXTREMUM_OR_ALL_GOAL_HINTS.any { hint -> goal.contains(hint) }

    private fun hasActiveEditableAndSubmitOnScreen(indexed: IndexedObservation?): Boolean {
        if (indexed == null || indexed.elements.isEmpty()) return false
        val hasEditable = indexed.elements.any { it.editable && it.enabled }
        if (!hasEditable) return false
        return indexed.elements.any { elem ->
            elem.clickable && elem.enabled && !elem.editable &&
                elem.label.trim().lowercase() in SUBMIT_LABELS
        }
    }

    private fun detectFormValidationError(
        indexed: IndexedObservation?,
        rawElements: List<String>,
    ): String? {
        val labels = indexed?.elements?.map { it.label } ?: rawElements
        for (raw in labels) {
            val text = raw.trim()
            if (text.isEmpty()) continue
            if (FORM_ERROR_KEYWORDS.any { kw -> text.contains(kw, ignoreCase = true) }) {
                return text.take(36)
            }
        }
        return null
    }
}
