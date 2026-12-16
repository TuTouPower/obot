package com.obot.app.agent

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 任务结束动作显式三态。 */
internal enum class FinishStatus(val wireValue: String) {
    SUCCESS("success"),
    PARTIAL("partial"),
    BLOCKED("blocked");

    companion object {
        fun fromWire(raw: String?): FinishStatus? = when (raw?.trim()?.lowercase()) {
            null, "", "success", "ok", "done", "completed", "finished" -> SUCCESS
            "partial", "partially_completed", "incomplete" -> PARTIAL
            "blocked", "failed", "cannot_complete", "stuck" -> BLOCKED
            else -> null
        }
    }
}

/** 语义化滑动方向。 */
internal enum class SwipeDirection(val wireValue: String) {
    UP("up"),
    DOWN("down"),
    LEFT("left"),
    RIGHT("right");

    companion object {
        fun fromWire(raw: String?): SwipeDirection? = when (raw?.trim()?.lowercase()) {
            "up" -> UP
            "down" -> DOWN
            "left" -> LEFT
            "right" -> RIGHT
            else -> null
        }
    }
}

/** 语义化滑动幅度档位：短滑浏览（严格小于半屏）与长滑翻页。 */
internal enum class SwipeMagnitude(val wireValue: String) {
    SHORT("short"),
    LONG("long");

    companion object {
        fun fromWire(raw: String?): SwipeMagnitude? = when (raw?.trim()?.lowercase()) {
            null, "", "short", "browse", "small", "medium", "normal" -> SHORT
            "long", "page", "flip", "large", "full" -> LONG
            else -> null
        }
    }
}

/** 机器可读的类型化动作错误码，替代基于字符串包含关键字的脆弱判错。 */
enum class ActionErrorCode {
    STALE_TARGET,
    MISSING_ACTION,
    UNKNOWN_ACTION,
    INVALID_RESPONSE,
    INVALID_ACTION_JSON,
    TOO_MANY_ACTIONS,
    FINISH_NOT_LAST,
    MISSING_TARGET_OR_COORDS,
    COORDINATE_OUT_OF_RANGE,
    MISSING_SWIPE_PARAMS,
    INVALID_SWIPE_DIRECTION,
    INVALID_SWIPE_MAGNITUDE,
    INVALID_FINISH_STATUS,
    EMPTY_TEXT,
    EMPTY_PACKAGE,
    EMPTY_MEMORY,
    TARGET_NOT_FOUND,
    TARGET_AMBIGUOUS,
    PASSWORD_FIELD_RESTRICTED,
    BUSY,
    RISK_BLOCKED,
    TEXT_INPUT_FAILED,
    LAUNCH_FAILED,
    PERIPHERAL_DISCONNECTED,
    ACTION_UNSUPPORTED,
    EXECUTION_ABORTED,
    EXECUTION_FAILED,
}

/** 类型化错误对象：携带错误码、人类可读说明、可恢复提示 `hint`、是否可重试与相近候选列表。 */
data class ActionError(
    val code: ActionErrorCode,
    val message: String,
    val hint: String = "",
    val retryable: Boolean = true,
    val candidates: List<String> = emptyList(),
)

/** 语义滑动安全轨迹规划器：确保所有语义轨迹避开顶栏通知下拉区、底栏手势区与左右边缘返回区。 */
internal object SemanticSwipePlanner {
    const val SAFE_TOP_Y = 160
    const val SAFE_BOTTOM_Y = 840
    const val SAFE_LEFT_X = 120
    const val SAFE_RIGHT_X = 880

    private val DEFAULT_CONTENT_RECT = NormalizedRect(
        left = SAFE_LEFT_X,
        top = SAFE_TOP_Y,
        right = SAFE_RIGHT_X,
        bottom = SAFE_BOTTOM_Y,
    )

    data class Trajectory(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
    )

    fun plan(
        direction: SwipeDirection,
        magnitude: SwipeMagnitude,
        containerBounds: NormalizedRect? = null,
        isScrollVerb: Boolean = false,
        preserveLegacyHorizontalDefault: Boolean = false,
    ): Trajectory {
        val effectiveDir = if (isScrollVerb) invertForScroll(direction) else direction
        if (containerBounds == null) {
            return planFullContent(effectiveDir, magnitude, preserveLegacyHorizontalDefault)
        }
        val safeRect = clampContainerToSafeZone(containerBounds)
        val cx = ((safeRect.left + safeRect.right) / 2).coerceIn(SAFE_LEFT_X, SAFE_RIGHT_X)
        val cy = ((safeRect.top + safeRect.bottom) / 2).coerceIn(SAFE_TOP_Y, SAFE_BOTTOM_Y)
        val availW = (safeRect.right - safeRect.left).coerceAtLeast(160)
        val availH = (safeRect.bottom - safeRect.top).coerceAtLeast(160)
        val ratio = if (magnitude == SwipeMagnitude.SHORT) 0.44 else 0.80

        return when (effectiveDir) {
            SwipeDirection.UP, SwipeDirection.DOWN -> {
                val rawSpan = (availH * ratio).roundToInt()
                val span = if (magnitude == SwipeMagnitude.SHORT) {
                    rawSpan.coerceIn(140, 440)
                } else {
                    rawSpan.coerceIn(220, availH)
                }
                val half = span / 2
                val lowY = (cy - half).coerceIn(safeRect.top, safeRect.bottom)
                val highY = (cy + half).coerceIn(safeRect.top, safeRect.bottom)
                if (effectiveDir == SwipeDirection.UP) {
                    Trajectory(cx, highY, cx, lowY)
                } else {
                    Trajectory(cx, lowY, cx, highY)
                }
            }
            SwipeDirection.LEFT, SwipeDirection.RIGHT -> {
                val rawSpan = (availW * ratio).roundToInt()
                val span = if (magnitude == SwipeMagnitude.SHORT) {
                    rawSpan.coerceIn(140, 440)
                } else {
                    rawSpan.coerceIn(220, availW)
                }
                val half = span / 2
                val lowX = (cx - half).coerceIn(safeRect.left, safeRect.right)
                val highX = (cx + half).coerceIn(safeRect.left, safeRect.right)
                if (effectiveDir == SwipeDirection.LEFT) {
                    Trajectory(highX, cy, lowX, cy)
                } else {
                    Trajectory(lowX, cy, highX, cy)
                }
            }
        }
    }

    private fun planFullContent(
        direction: SwipeDirection,
        magnitude: SwipeMagnitude,
        preserveLegacyHorizontalDefault: Boolean,
    ): Trajectory = when (magnitude) {
        SwipeMagnitude.SHORT -> when (direction) {
            SwipeDirection.UP -> Trajectory(500, 720, 500, 360)
            SwipeDirection.DOWN -> Trajectory(500, 320, 500, 680)
            SwipeDirection.LEFT -> if (preserveLegacyHorizontalDefault) {
                Trajectory(780, 500, 220, 500)
            } else {
                Trajectory(680, 500, 320, 500)
            }
            SwipeDirection.RIGHT -> if (preserveLegacyHorizontalDefault) {
                Trajectory(220, 500, 780, 500)
            } else {
                Trajectory(320, 500, 680, 500)
            }
        }
        SwipeMagnitude.LONG -> when (direction) {
            SwipeDirection.UP -> Trajectory(500, 810, 500, 190)
            SwipeDirection.DOWN -> Trajectory(500, 190, 500, 810)
            SwipeDirection.LEFT -> Trajectory(840, 500, 160, 500)
            SwipeDirection.RIGHT -> Trajectory(160, 500, 840, 500)
        }
    }

    private fun clampContainerToSafeZone(bounds: NormalizedRect): NormalizedRect {
        var left = bounds.left.coerceIn(SAFE_LEFT_X, SAFE_RIGHT_X - 40)
        var right = bounds.right.coerceIn(left + 40, SAFE_RIGHT_X)
        if (right - left < 160) {
            val midX = ((bounds.left + bounds.right) / 2).coerceIn(SAFE_LEFT_X + 80, SAFE_RIGHT_X - 80)
            left = max(SAFE_LEFT_X, midX - 120)
            right = min(SAFE_RIGHT_X, midX + 120)
        }
        var top = bounds.top.coerceIn(SAFE_TOP_Y, SAFE_BOTTOM_Y - 40)
        var bottom = bounds.bottom.coerceIn(top + 40, SAFE_BOTTOM_Y)
        if (bottom - top < 160) {
            val midY = ((bounds.top + bounds.bottom) / 2).coerceIn(SAFE_TOP_Y + 80, SAFE_BOTTOM_Y - 80)
            top = max(SAFE_TOP_Y, midY - 120)
            bottom = min(SAFE_BOTTOM_Y, midY + 120)
        }
        return NormalizedRect(left, top, right, bottom)
    }

    private fun invertForScroll(direction: SwipeDirection): SwipeDirection = when (direction) {
        SwipeDirection.DOWN -> SwipeDirection.UP
        SwipeDirection.UP -> SwipeDirection.DOWN
        SwipeDirection.RIGHT -> SwipeDirection.LEFT
        SwipeDirection.LEFT -> SwipeDirection.RIGHT
    }
}

/** 语义动作落点解析结果。 */
internal sealed class SemanticResolution {
    data class Resolved(
        val action: AgentAction,
        val matchedRef: String? = null,
        val matchedLabel: String? = null,
        val usedCoordinateFallback: Boolean = false,
    ) : SemanticResolution()

    data class Failed(
        val error: ActionError,
    ) : SemanticResolution()
}

/** 将携带 `@编号` 或文本语义目标的 `click` / `long_press` / `swipe` / `type_text` 解析为精准物理坐标动作。 */
internal object SemanticActionResolver {
    fun resolve(action: AgentAction, toolbox: HarnessToolbox): SemanticResolution = when (action) {
        is AgentAction.TapElement -> resolvePointTarget(
            target = action.target,
            fallbackX = action.fallbackX,
            fallbackY = action.fallbackY,
            toolbox = toolbox,
            buildResolved = { x, y -> AgentAction.Tap(x, y) },
        )
        is AgentAction.LongPress -> {
            val semanticTarget = action.target?.trim()?.takeIf { it.isNotEmpty() }
            if (semanticTarget == null) {
                SemanticResolution.Resolved(action)
            } else {
                resolvePointTarget(
                    target = semanticTarget,
                    fallbackX = action.fallbackX,
                    fallbackY = action.fallbackY,
                    toolbox = toolbox,
                    buildResolved = { x, y -> AgentAction.LongPress(x = x, y = y, durationMs = action.durationMs) },
                )
            }
        }
        is AgentAction.Swipe -> resolveSwipeContainer(action, toolbox)
        is AgentAction.Type -> resolveTypeTarget(action, toolbox)
        else -> SemanticResolution.Resolved(action)
    }

    private fun resolvePointTarget(
        target: String,
        fallbackX: Int?,
        fallbackY: Int?,
        toolbox: HarnessToolbox,
        buildResolved: (Int, Int) -> AgentAction,
    ): SemanticResolution {
        // 兜底越界前置拒绝（t0143 f0004）：与协议层严格口径一致，不因目标命中而短路放行。
        if ((fallbackX != null && fallbackX !in 0..1000) || (fallbackY != null && fallbackY !in 0..1000)) {
            return SemanticResolution.Failed(
                ActionError(
                    code = ActionErrorCode.COORDINATE_OUT_OF_RANGE,
                    message = "兜底坐标超出 0..1000 范围（$fallbackX,$fallbackY），已拒绝执行",
                    hint = "请提供 0..1000 归一化坐标，勿发送截图像素值",
                    retryable = true,
                ),
            )
        }
        val resolution = toolbox.resolveTarget(target)
        if (resolution is TargetResolution.Ambiguous) return ambiguousTarget(resolution)
        if (resolution is TargetResolution.Matched) {
            return SemanticResolution.Resolved(
                action = buildResolved(resolution.centerX, resolution.centerY),
                matchedRef = resolution.element.ref.takeIf { it != "@0" },
                matchedLabel = resolution.element.label,
                usedCoordinateFallback = false,
            )
        }
        if (fallbackX != null && fallbackY != null) {
            return SemanticResolution.Resolved(
                action = buildResolved(fallbackX, fallbackY),
                usedCoordinateFallback = true,
            )
        }
        val notFound = resolution as? TargetResolution.NotFound
        val candidates = notFound?.candidates?.map { elem ->
            "${elem.ref} ${elem.label}".trim()
        }.orEmpty()
        val hint = notFound?.diagnosticHint
            ?: "未在当前界面控件树找到「$target」，请核对 @编号、先滑动查找或提供 x,y 兜底坐标"
        return SemanticResolution.Failed(
            ActionError(
                code = ActionErrorCode.TARGET_NOT_FOUND,
                message = "未找到目标控件「$target」",
                hint = hint,
                retryable = true,
                candidates = candidates,
            ),
        )
    }

    private fun resolveSwipeContainer(
        action: AgentAction.Swipe,
        toolbox: HarnessToolbox,
    ): SemanticResolution {
        val container = action.containerTarget?.trim()?.takeIf { it.isNotEmpty() }
            ?: return SemanticResolution.Resolved(action)
        val dir = action.semanticDirection ?: SwipeDirection.UP
        val mag = action.semanticMagnitude ?: SwipeMagnitude.SHORT
        if (container.equals("full", ignoreCase = true) || container.equals("content", ignoreCase = true)) {
            val planned = SemanticSwipePlanner.plan(dir, mag, containerBounds = null)
            return SemanticResolution.Resolved(
                AgentAction.Swipe(planned.x1, planned.y1, planned.x2, planned.y2, action.durationMs),
            )
        }
        return when (val resolution = toolbox.resolveTarget(container)) {
            is TargetResolution.Ambiguous -> ambiguousTarget(resolution)
            is TargetResolution.Matched -> {
                val planned = SemanticSwipePlanner.plan(dir, mag, containerBounds = resolution.element.bounds)
                SemanticResolution.Resolved(
                    action = AgentAction.Swipe(planned.x1, planned.y1, planned.x2, planned.y2, action.durationMs),
                    matchedRef = resolution.element.ref,
                    matchedLabel = resolution.element.label,
                )
            }
            else -> {
                val notFound = resolution as? TargetResolution.NotFound
                SemanticResolution.Failed(
                    ActionError(
                        code = ActionErrorCode.TARGET_NOT_FOUND,
                        message = "未找到滑动区域控件「$container」",
                        hint = notFound?.diagnosticHint ?: "未找到滑动容器「$container」，请改用全屏内容区方向滑动或核对 @编号",
                        retryable = true,
                        candidates = notFound?.candidates?.map { "${it.ref} ${it.label}".trim() }.orEmpty(),
                    ),
                )
            }
        }
    }

    private fun resolveTypeTarget(
        action: AgentAction.Type,
        toolbox: HarnessToolbox,
    ): SemanticResolution {
        val rawTarget = action.target?.trim()?.takeIf { it.isNotEmpty() }
            ?: return SemanticResolution.Resolved(action)
        if (action.resolvedTargetX != null && action.resolvedTargetY != null) {
            return SemanticResolution.Resolved(action)
        }
        return when (val resolution = toolbox.resolveTarget(rawTarget)) {
            is TargetResolution.Ambiguous -> ambiguousTarget(resolution)
            is TargetResolution.Matched -> SemanticResolution.Resolved(
                action = action.withResolvedPoint(resolution.centerX, resolution.centerY),
                matchedRef = resolution.element.ref,
                matchedLabel = resolution.element.label,
            )
            else -> {
                val notFound = resolution as? TargetResolution.NotFound
                SemanticResolution.Failed(
                    ActionError(
                        code = ActionErrorCode.TARGET_NOT_FOUND,
                        message = "未找到目标输入框「$rawTarget」",
                        hint = notFound?.diagnosticHint ?: "未找到输入框「$rawTarget」，请先点击聚焦目标输入框或核对 @编号",
                        retryable = true,
                        candidates = notFound?.candidates?.map { "${it.ref} ${it.label}".trim() }.orEmpty(),
                    ),
                )
            }
        }
    }

    private fun ambiguousTarget(resolution: TargetResolution.Ambiguous): SemanticResolution.Failed {
        val candidates = resolution.candidateDescriptions()
        return SemanticResolution.Failed(ActionError(
            code = ActionErrorCode.TARGET_AMBIGUOUS,
            message = "当前画面有多个同名控件「${resolution.query}」",
            hint = "请用 @编号 指定目标：${candidates.joinToString("、")}",
            candidates = candidates,
        ))
    }
}
