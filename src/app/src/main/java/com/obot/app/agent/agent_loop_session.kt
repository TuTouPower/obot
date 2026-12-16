package com.obot.app.agent

internal class AgentLoopSession(
    enforceRiskZones: Boolean = true,
    resolveLaunchPackage: (String) -> String? = { it },
) {
    val executed = mutableListOf<AgentAction>()
    val guardrails = ActionGuardrailState(enforceRiskZones, resolveLaunchPackage)

    /** 本轮用户原始目标（续跑时为组合目标）：不可逆授权判定只认此文本（t0112）。 */
    var originalGoal: String = ""
    val notebook = TaskNotebook()
    val ledger = StepMemoryLedger()
    val avoidGuard = AvoidGuard()
    val visitedPackages = mutableSetOf<String>()
    var cachedFrame: AgentFrame? = null
    var cachedPackage: String? = null
    var cachedSignature: String? = null
    var preActionIndexed: IndexedObservation? = null
    var preActionPackage: String = ""
    var currentSourceLabel: String = ""
    var pendingStepAddedNotes: List<String> = emptyList()
    var lastChainRawTailAction: AgentAction? = null
    var lastChainTailAction: AgentAction? = null
    var lastChainTextUnverified = false
    var hasUnverifiedTextInput = false
    var hasUnsubmittedTypedDraft = false
    var lastOutcomeTier: StepOutcomeTier? = null
    var lastStepWasBlocked = false
    var lastStepSwipeBoundary = false
    var lastStepDigestChanged = false
    var lastStepVisualProgressed = false
    var majorViewChange = false
    var executedSwipes = 0
    var hasSortedOrFiltered = false
    var hasUnconfirmedScroll = false
    var lastExecutedAction: AgentAction? = null
    var pendingPrematureFinishReason: String? = null
    var forceFreshCapture = false
    var lastStepWasPureQueryTool = false
    var explicitImageRequested = false
    var stuck = 0
    var guardBlocks = 0
    var staleTransitions = 0
    var consecutiveToolCalls = 0
    var pendingGuardBlock: GuardOutcome.BlockRecoverable? = null
    var lastActionSummary: String? = null
    var lastReceiptSummary: String? = null
    var lastToolOutput: String? = null
    var lastScreenChanged: Boolean? = null

    fun cacheFrame(frame: AgentFrame, foregroundPkg: String, signature: String?) {
        cachedFrame = frame
        cachedPackage = foregroundPkg
        cachedSignature = signature
        forceFreshCapture = false
    }

    fun invalidateCachedFrame() {
        cachedFrame = null
        cachedPackage = null
        cachedSignature = null
        forceFreshCapture = true
    }

    fun finishWith(
        status: String,
        reply: String = "",
        blockedReason: String = "",
        finishStatus: FinishStatus? = null,
        handoffKind: RiskHandoffKind? = null,
    ): RunResult {
        val snap = notebook.snapshot()
        return RunResult(
            status = status,
            stepsExecuted = executed.size,
            reply = reply,
            blockedReason = blockedReason,
            actions = executed,
            notes = snap.notes,
            noteProgress = snap.progress,
            finishStatus = finishStatus,
            noteEntries = snap.entries,
            handoffKind = handoffKind,
        )
    }
}

internal sealed class AgentStepResolution {
    object Continue : AgentStepResolution()
    object RetryTransientTransition : AgentStepResolution()
    data class Terminate(val result: RunResult) : AgentStepResolution()
}
