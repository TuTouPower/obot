package com.obot.app.agent

/** 动作执行回读后的四档状态分类（t059）。 */
internal enum class StepOutcomeTier(val wireValue: String, val label: String) {
    PROGRESSED("progressed", "有效推进"),
    WRONG_PAGE("wrong_page", "跳错页"),
    NO_CHANGE("no_change", "实质无变化"),
    UNCERTAIN("uncertain", "加载不确定"),
}

/** 单步轨迹记录（纯文本，不含任何历史截图字节）。 */
internal data class StepLedgerEntry(
    val step: Int,
    val sourceLabel: String,
    val actionSummary: String,
    val neutralActionTag: String,
    val receiptSummary: String,
    val outcomeTier: StepOutcomeTier,
    val recordedNotes: List<String> = emptyList(),
) {
    fun formatRecentLine(): String =
        "步$step [$sourceLabel] $actionSummary → $receiptSummary（判定：${outcomeTier.wireValue}）"
}

/** 早期历史压缩段机器不变量校验结果。 */
internal data class CapsuleValidationResult(
    val valid: Boolean,
    val violations: List<String> = emptyList(),
)

/**
 * 早期步骤压缩摘要机器不变量校验器（参考 Artemis `step_capsule`）：
 * 1. 必须覆盖完整早期步号区间 `expectedStartStep..expectedEndStep`（头部区间一致且每个步号不漏）；
 * 2. 严禁出现主观判定词（「成功」「已完成」「失败」「顺利」「successfully」「completed」「failed」等）；
 * 3. 严禁残留任何失效坐标（如 `(420, 680)`、`x=500`、`500,720..500,360`）；
 * 4. 早期步骤中写入过的小账本事实必须在压缩段中点名保留。
 */
internal object StepCapsuleValidator {
    private val FORBIDDEN_VERDICT_WORDS = listOf(
        "成功", "已完成", "失败", "顺利", "搞定", "完美",
        "successfully", "completed", "failed", "succeeded",
    )

    private val COORD_PAIR_REGEX = Regex("""\(\s*\d{1,4}\s*,\s*\d{1,4}""")
    private val COORD_RANGE_REGEX = Regex("""\b\d{2,4}\s*,\s*\d{2,4}\s*(?:->|\.\.)\s*\d{2,4}\s*,\s*\d{2,4}\b""")
    private val COORD_ASSIGN_REGEX = Regex("""\b(?:x|y|x1|y1|x2|y2)\s*[:=]\s*\d{1,4}\b""", RegexOption.IGNORE_CASE)
    private val HEADER_RANGE_REGEX = Regex("""\[早期历史摘要\s+步(\d+)\.\.步(\d+)\]""")

    fun validate(
        capsule: String,
        expectedStartStep: Int,
        expectedEndStep: Int,
        requiredNotes: List<String> = emptyList(),
    ): CapsuleValidationResult {
        val violations = mutableListOf<String>()
        if (expectedStartStep > expectedEndStep) {
            return CapsuleValidationResult(false, listOf("步号区间非法: $expectedStartStep..$expectedEndStep"))
        }

        val headerMatch = HEADER_RANGE_REGEX.find(capsule)
        if (headerMatch == null) {
            violations += "缺少标准早期步号区间头 [早期历史摘要 步$expectedStartStep..步$expectedEndStep]"
        } else {
            val actualStart = headerMatch.groupValues[1].toIntOrNull()
            val actualEnd = headerMatch.groupValues[2].toIntOrNull()
            if (actualStart != expectedStartStep || actualEnd != expectedEndStep) {
                violations += "步号区间头不匹配：期望 步$expectedStartStep..步$expectedEndStep，实际 步$actualStart..步$actualEnd"
            }
        }

        for (stepNum in expectedStartStep..expectedEndStep) {
            if (!Regex("""步$stepNum(?!\d)""").containsMatchIn(capsule)) {
                violations += "早期步号区间覆盖缺漏：未覆盖 步$stepNum"
            }
        }

        val lower = capsule.lowercase()
        val hitWords = FORBIDDEN_VERDICT_WORDS.filter { word -> lower.contains(word.lowercase()) }
        if (hitWords.isNotEmpty()) {
            violations += "包含禁止的主观成败判定词：${hitWords.joinToString("、")}"
        }

        if (COORD_PAIR_REGEX.containsMatchIn(capsule) ||
            COORD_RANGE_REGEX.containsMatchIn(capsule) ||
            COORD_ASSIGN_REGEX.containsMatchIn(capsule)
        ) {
            violations += "包含禁止残留的失效坐标"
        }

        for (note in requiredNotes) {
            val clean = sanitizeNeutralText(note).take(24).trim()
            if (clean.isNotEmpty() && !capsule.contains(clean)) {
                violations += "遗漏早期步骤已记录的小账本事实：$clean"
            }
        }

        return CapsuleValidationResult(violations.isEmpty(), violations)
    }

    internal fun sanitizeNeutralText(raw: String): String {
        var text = raw
        text = text.replace(COORD_RANGE_REGEX, "区间位移")
        text = Regex("""\(\s*\d{1,4}\s*,\s*\d{1,4}(?:\s*,\s*\d+ms)?\s*\)""").replace(text, "")
        text = COORD_PAIR_REGEX.replace(text, "(")
        text = COORD_ASSIGN_REGEX.replace(text, "定位参数")
        val replacements = listOf(
            "已完成" to "已结束该步",
            "成功" to "已送达",
            "失败" to "未达预期",
            "顺利" to "按序",
            "搞定" to "已处理",
            "完美" to "完整",
            "successfully" to "delivered",
            "completed" to "processed",
            "failed" to "unmatched",
            "succeeded" to "delivered",
        )
        for ((bad, neutral) in replacements) {
            text = text.replace(bad, neutral, ignoreCase = true)
        }
        return text.replace(Regex("\\s+"), " ").trim()
    }
}

/**
 * 单任务轨迹记忆账本：
 * - 固定提供最近 `RECENT_WINDOW = 5` 步纯文本轨迹；
 * - 当总历史超过 5 步时，自动将早期 `1..(N-5)` 步压缩为中立客观事实段并执行 `StepCapsuleValidator` 强校验；
 * - 单独追踪「连续无结构推进且小账本无新增」步数，与 `maxSteps` / `maxDurationMs` 分离检测原地空转。
 */
internal class StepMemoryLedger(
    private val recentWindow: Int = RECENT_WINDOW,
) {
    private val entries = mutableListOf<StepLedgerEntry>()
    var stagnantWithoutNotebookStreak: Int = 0
        private set

    private val pageSignatures = ArrayDeque<String>()

    /** 跨页乒乓循环是否已检出（t0143）：同签名在窗口内复现达阈值且窗口含异签名。 */
    var pageCycleDetected: Boolean = false
        private set

    /** 检出时的交替签名序列证据（尾部窗口签名截断串），供熔断回执引用（t0143）。 */
    var pageCycleEvidence: String = ""
        private set

    /** 连续无新增小账本条目的步数：循环判定要求该窗口内零笔记进展（t0143）。 */
    private var stepsWithoutNotebookGrowth: Int = 0

    /**
     * 记录本步页面签名并判定乒乓循环（t0143）：最近签名序列呈严格两页交替
     * （ABABAB）且该窗口内小账本零新增时判循环；正常多页往返（含三页循环/列表回访）、
     * 同页原地重复与持续滚动（签名持续新）均不判，避免正常任务回访页面误杀。
     */
    fun recordPageSignature(signature: String?, madeProgress: Boolean = false): Boolean {
        if (signature.isNullOrBlank()) return false
        stepsWithoutNotebookGrowth = if (madeProgress) 0 else stepsWithoutNotebookGrowth + 1
        pageSignatures.addLast(signature)
        while (pageSignatures.size > PAGE_CYCLE_WINDOW) pageSignatures.removeFirst()
        val tail = pageSignatures.takeLast(PAGE_CYCLE_PATTERN_LENGTH)
        val detected = tail.size == PAGE_CYCLE_PATTERN_LENGTH &&
            tail[0] == tail[2] && tail[2] == tail[4] &&
            tail[1] == tail[3] && tail[3] == tail[5] &&
            tail[0] != tail[1] &&
            stepsWithoutNotebookGrowth >= PAGE_CYCLE_PATTERN_LENGTH
        if (detected) {
            pageCycleDetected = true
            val counts = tail.groupingBy { it }.eachCount()
            pageCycleEvidence = counts.entries.joinToString("，") { (sig, count) -> "「${sig.take(36)}」×$count" }
        }
        return detected
    }

    fun recordStep(
        action: AgentAction?,
        sourceLabel: String,
        actionSummary: String,
        receiptSummary: String,
        outcomeTier: StepOutcomeTier,
        newlyAddedNotes: List<String>,
    ) {
        val nextStep = entries.size + 1
        val neutralTag = buildNeutralActionTag(action)
        entries += StepLedgerEntry(
            step = nextStep,
            sourceLabel = sourceLabel.ifBlank { "当前页" },
            actionSummary = sanitizeRecentAction(actionSummary),
            neutralActionTag = neutralTag,
            receiptSummary = receiptSummary.ifBlank { outcomeTier.label },
            outcomeTier = outcomeTier,
            recordedNotes = newlyAddedNotes,
        )
        if (outcomeTier == StepOutcomeTier.PROGRESSED || newlyAddedNotes.isNotEmpty()) {
            stagnantWithoutNotebookStreak = 0
        } else {
            stagnantWithoutNotebookStreak++
        }
    }

    fun recentSteps(): List<StepLedgerEntry> =
        if (entries.size <= recentWindow) entries.toList() else entries.takeLast(recentWindow)

    fun earlyCapsule(): String? {
        if (entries.size <= recentWindow) return null
        val cutoff = entries.size - recentWindow
        val early = entries.subList(0, cutoff)
        val startStep = early.first().step
        val endStep = early.last().step
        val requiredNotes = early.flatMap { it.recordedNotes }
        val candidate = renderNeutralCapsule(early, startStep, endStep)
        val check = StepCapsuleValidator.validate(candidate, startStep, endStep, requiredNotes)
        if (check.valid) return candidate
        return renderStrictFallbackCapsule(early, startStep, endStep)
    }

    fun stagnationWarningIfAny(warnThreshold: Int = DEFAULT_STAGNATION_WARN_STEPS): String? {
        if (stagnantWithoutNotebookStreak < warnThreshold.coerceAtLeast(2)) return null
        return "连续 $stagnantWithoutNotebookStreak 步页面结构无有效推进且小账本无新增条目，请立即停止原地空转，切换入口/返回重找或以 finish(partial/blocked) 如实结案"
    }

    private fun renderNeutralCapsule(
        early: List<StepLedgerEntry>,
        startStep: Int,
        endStep: Int,
    ): String {
        val parts = early.map { entry ->
            val src = StepCapsuleValidator.sanitizeNeutralText(entry.sourceLabel).take(22)
            val act = StepCapsuleValidator.sanitizeNeutralText(entry.neutralActionTag).take(26)
            val delta = StepCapsuleValidator.sanitizeNeutralText(entry.receiptSummary).take(36)
            val notePart = if (entry.recordedNotes.isEmpty()) {
                ""
            } else {
                val joined = entry.recordedNotes.joinToString("、") {
                    StepCapsuleValidator.sanitizeNeutralText(it).take(24)
                }
                "，记入账本[$joined]"
            }
            "步${entry.step}($src)：执行$act，观察到$delta$notePart"
        }
        return "[早期历史摘要 步$startStep..步$endStep] ${parts.joinToString("；")}。"
    }

    private fun renderStrictFallbackCapsule(
        early: List<StepLedgerEntry>,
        startStep: Int,
        endStep: Int,
    ): String {
        val parts = early.map { entry ->
            val notePart = if (entry.recordedNotes.isEmpty()) {
                ""
            } else {
                val joined = entry.recordedNotes.joinToString("、") {
                    StepCapsuleValidator.sanitizeNeutralText(it).take(24)
                }
                "，记入账本[$joined]"
            }
            "步${entry.step}：${entry.neutralActionTag}（${entry.outcomeTier.wireValue}）$notePart"
        }
        return "[早期历史摘要 步$startStep..步$endStep] ${parts.joinToString("；")}。"
    }

    private fun sanitizeRecentAction(summary: String): String =
        summary.replace('\n', ' ').trim().take(72)

    private fun buildNeutralActionTag(action: AgentAction?): String = when (action) {
        is AgentAction.TapElement -> "点击控件「${StepCapsuleValidator.sanitizeNeutralText(action.target).take(18)}」"
        is AgentAction.Tap -> "点按目标区域"
        is AgentAction.LongPress -> {
            val tgt = action.target?.takeIf { it.isNotBlank() }
            if (tgt != null) "长按控件「${StepCapsuleValidator.sanitizeNeutralText(tgt).take(18)}」" else "长按目标区域"
        }
        is AgentAction.Swipe -> {
            val dir = action.semanticDirection?.wireValue ?: "轨迹"
            "滑动浏览($dir)"
        }
        is AgentAction.Type -> "输入文本「${StepCapsuleValidator.sanitizeNeutralText(action.text).take(14)}」"
        is AgentAction.Launch -> "拉起应用(${StepCapsuleValidator.sanitizeNeutralText(action.packageName).take(24)})"
        is AgentAction.Key -> "按键动作(${action.combo.take(12)})"
        is AgentAction.Wait -> "短暂等待"
        AgentAction.Back -> "系统返回"
        AgentAction.Home -> "返回桌面"
        else -> "界面交互"
    }

    companion object {
        const val RECENT_WINDOW = 5
        const val DEFAULT_STAGNATION_WARN_STEPS = 2
        const val PAGE_CYCLE_WINDOW = 8
        const val PAGE_CYCLE_PATTERN_LENGTH = 6
    }
}
