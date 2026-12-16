package com.obot.app.agent

/**
 * 确定性多步动作连发辅助规则：
 * - 单轮连发最多执行 MAX_CHAIN_ACTIONS 步，超出由调用方截断；
 * - 第 2 步起实时复检前台包名是否跳变，以及 `Type` 动作前是否已有聚焦输入框或前序点击；
 * - 统一动作摘要与风险/文本提取，供 Runtime 与 VLM 观察上下文复用。
 */
internal object ActionChaining {

    fun checkMidChainTransition(
        stepIndex: Int,
        action: AgentAction,
        expectedPackage: String,
        snapshot: UiSnapshot,
        priorActions: List<AgentAction>,
    ): String? {
        if (stepIndex <= 0) return null
        if (snapshot.foregroundPackage != expectedPackage) {
            val current = snapshot.foregroundPackage.ifBlank { "未知" }
            return "连发第 ${stepIndex + 1} 步前中止：前台从 $expectedPackage 切换为 $current，已重新取帧决策"
        }
        if (action is AgentAction.Type && action.target == null && !isTypeTargetReady(snapshot, priorActions)) {
            return "连发第 ${stepIndex + 1} 步前中止：输入框未获得聚焦，已重新取帧决策"
        }
        return null
    }

    fun isTypeTargetReady(snapshot: UiSnapshot, priorActions: List<AgentAction>): Boolean {
        if (snapshot.editableFields.isNotEmpty()) {
            return snapshot.editableFields.any { it.focused }
        }
        val lastMeaningful = priorActions.lastOrNull { it !is AgentAction.Wait } ?: return false
        return lastMeaningful is AgentAction.Tap ||
            lastMeaningful is AgentAction.TapElement ||
            lastMeaningful is AgentAction.LongPress ||
            lastMeaningful is AgentAction.Type
    }

    fun buildChainSummary(
        executedSummaries: List<String>,
        abortReason: String? = null,
        truncatedTo: Int? = null,
    ): String {
        val base = executedSummaries.joinToString("；")
        val note = when {
            abortReason != null -> abortReason
            truncatedTo != null -> "连发动作超出上限，仅执行前 $truncatedTo 步"
            else -> null
        }
        return when {
            base.isBlank() -> note.orEmpty()
            note.isNullOrBlank() -> base
            else -> "$base；$note"
        }
    }

    fun textOf(action: AgentAction): String = when (action) {
        is AgentAction.Type -> action.text
        is AgentAction.Key -> action.combo
        is AgentAction.Launch -> action.packageName
        is AgentAction.TapElement -> action.target
        is AgentAction.LongPress -> action.target.orEmpty()
        else -> ""
    }

    fun formatAction(action: AgentAction): String = when (action) {
        is AgentAction.Tap -> "tap(${action.x}, ${action.y})"
        is AgentAction.TapElement -> "tap_element(${action.target.take(20)})"
        is AgentAction.LongPress -> {
            val tgt = action.target?.takeIf { it.isNotBlank() }
            if (tgt != null) {
                "long_press($tgt, ${action.durationMs}ms)"
            } else {
                "long_press(${action.x}, ${action.y}, ${action.durationMs}ms)"
            }
        }
        is AgentAction.Swipe -> {
            val dir = action.semanticDirection
            val mag = action.semanticMagnitude
            if (dir != null) {
                val scope = action.containerTarget?.let { ", @$it" }.orEmpty()
                "swipe(${dir.wireValue}, ${(mag ?: SwipeMagnitude.SHORT).wireValue}$scope -> ${action.x1},${action.y1}..${action.x2},${action.y2})"
            } else {
                "swipe(${action.x1}, ${action.y1} -> ${action.x2}, ${action.y2})"
            }
        }
        is AgentAction.Pinch -> "pinch(${action.x}, ${action.y}, ${if (action.directionIn) "in" else "out"} ${action.magnitude})"
        is AgentAction.DoubleTap -> "double_tap(${action.x}, ${action.y})"
        is AgentAction.Drag -> "drag(${action.x1}, ${action.y1} -> ${action.x2}, ${action.y2})"
        is AgentAction.Type -> "type(${action.text.take(20)})"
        is AgentAction.Key -> "key(${action.combo})"
        is AgentAction.Launch -> "launch(${action.packageName})"
        is AgentAction.Wait -> "wait(${action.ms}ms)"
        is AgentAction.ListApps -> "list_apps(${action.query.take(16)})"
        AgentAction.ReadScreen -> "read_screen"
        AgentAction.RequestImage -> "request_image"
        is AgentAction.Remember -> "remember(${action.key.take(16)})"
        AgentAction.Back -> "back"
        AgentAction.Home -> "home"
        is AgentAction.Finish -> "finish(${action.finishStatus.wireValue})"
    }

    fun buildExecutedSummary(action: AgentAction, result: ExecutionResult): String {
        val receipt = result.textReceipt
        if (action is AgentAction.Type && receipt != null) {
            return "${formatAction(action)} ${receipt.formatHonestSummary(action.text)}"
        }
        return when {
            action is AgentAction.Type && !result.textCommitted ->
                "${formatAction(action)} 未确认上屏（${result.reason.ifBlank { "目标输入框可能未填入" }}）"
            else -> "${formatAction(action)} 已执行"
        }
    }
}
