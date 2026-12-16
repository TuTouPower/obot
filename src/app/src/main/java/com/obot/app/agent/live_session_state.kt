package com.obot.app.agent

internal enum class CapsulePhase {
    HIDDEN,
    RUNNING,
    SPEAKING,
    ASKING,
    STOPPED,
    HANDOFF,
}

internal data class LiveSessionState(
    val activeGoal: String = "",
    val displayGoal: String = "",
    val source: String = TaskRecord.SOURCE_TYPED,
    val wakeWord: String = "",
    val phase: CapsulePhase = CapsulePhase.HIDDEN,
    val stepText: String = "",
    val stepsCompleted: Int = 0,
    val liveNotes: List<String> = emptyList(),
    val liveProgress: String? = null,
    val pendingQuestion: String? = null,
    /** 待确认问题提出时刻（不可逆确认过期判定，t0112 f0006）。 */
    val pendingQuestionAtMs: Long = 0L,
    /** 不可逆确认已过期墓碑：迟到回答不得再续跑（t0112 f0006/f0011）。 */
    val irreversibleExpired: Boolean = false,
    val voiceListening: Boolean = false,
    val handoffReason: String? = null,
    val handoffKind: RiskHandoffKind? = null,
    val speaking: Boolean = false,
    val speakingText: String = "",
) {
    fun effectiveHandoffKind(): RiskHandoffKind =
        handoffKind ?: RiskHandoffKind.inferFromText(
            listOfNotNull(handoffReason, stepText).joinToString(" "),
        )
}
