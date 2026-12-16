package com.obot.app.agent

import com.obot.app.agent.LocalAgentRuntime.Companion.STATUS_ASK_USER
import com.obot.app.agent.LocalAgentRuntime.Companion.STATUS_BLOCKED_DECISION
import com.obot.app.agent.LocalAgentRuntime.Companion.STATUS_BLOCKED_EXECUTION
import com.obot.app.agent.LocalAgentRuntime.Companion.STATUS_BLOCKED_RISK
import com.obot.app.agent.LocalAgentRuntime.Companion.STATUS_FINISHED
import com.obot.app.agent.LocalAgentRuntime.Companion.STATUS_FINISHED_BLOCKED
import com.obot.app.agent.LocalAgentRuntime.Companion.STATUS_FINISHED_PARTIAL
import com.obot.app.agent.LocalAgentRuntime.Companion.STATUS_STOPPED
import com.obot.app.agent.LocalAgentRuntime.Companion.STATUS_STOPPED_STUCK

/** Revalidates and dispatches each action, then settles any actions already executed. */
internal class AgentActionChain(
    private val config: AgentRunConfig,
    private val observer: UiObserver,
    private val actuator: Actuator,
    private val feedback: AgentFeedback,
    private val stop: HardStopController,
    private val toolbox: HarnessToolbox,
    private val onStepSnapshot: ((Int, NotebookSnapshot) -> Unit)?,
    private val observationRuntime: AgentObservationRuntime,
) {
    private sealed class ChainStepOutcome {
        object Executed : ChainStepOutcome()
        data class AbortAndReadback(val reason: String) : ChainStepOutcome()
        data class ResolveStep(val resolution: AgentStepResolution) : ChainStepOutcome()
    }

    fun verifyAndFinishOrContinue(
        goal: String,
        finishAction: AgentAction.Finish,
        decision: Decision,
        session: AgentLoopSession,
        inChainAfterProgress: Boolean = false,
    ): AgentStepResolution {
        val currentIndexed = observer.observeIndexed() ?: session.preActionIndexed
        val check = FinishConsistencyVerifier.verify(
            goal = goal,
            finishAction = finishAction,
            executedScreenActions = session.executed.size,
            hasUnverifiedTextInput = session.hasUnverifiedTextInput,
            hasUnsubmittedTypedDraft = if (inChainAfterProgress) false else session.hasUnsubmittedTypedDraft,
            lastStepOutcome = if (inChainAfterProgress) StepOutcomeTier.PROGRESSED else session.lastOutcomeTier,
            lastStepWasBlocked = if (inChainAfterProgress) false else session.lastStepWasBlocked,
            wasDuplicateSendGuard = session.pendingGuardBlock?.reason?.contains("重复点击同一发送") == true,
            lastStepSwipeBoundary = if (inChainAfterProgress) false else session.lastStepSwipeBoundary,
            lastStepDigestChanged = if (inChainAfterProgress) false else session.lastStepDigestChanged,
            currentIndexed = currentIndexed,
            currentElements = observer.elements(),
            executedSwipes = session.executedSwipes,
            hasSortedOrFiltered = session.hasSortedOrFiltered,
            lastExecutedAction = session.lastExecutedAction,
            lastStepVisualProgressed = if (inChainAfterProgress) false else session.lastStepVisualProgressed,
            hasUnconfirmedScroll = if (inChainAfterProgress) false else session.hasUnconfirmedScroll,
        )
        if (check is FinishVerification.RejectPremature) {
            session.pendingPrematureFinishReason = check.reason
            session.lastActionSummary = check.feedbackHint
            session.lastToolOutput = check.feedbackHint
            session.lastScreenChanged = false
            session.explicitImageRequested = true
            feedback.notify(check.feedbackHint, FeedbackCategory.STEP_PROGRESS)
            return AgentStepResolution.Continue
        }
        session.pendingPrematureFinishReason = null
        return AgentStepResolution.Terminate(finishTask(finishAction, decision, session))
    }

    private fun finishTask(finishAction: AgentAction.Finish, decision: Decision, session: AgentLoopSession): RunResult {
        val summary = finishAction.summary ?: decision.reply.orEmpty()
        return when (finishAction.finishStatus) {
            FinishStatus.SUCCESS -> {
                feedback.notify(summary.ifBlank { "任务完成" }, FeedbackCategory.FINAL_RESULT)
                session.finishWith(STATUS_FINISHED, reply = summary, finishStatus = FinishStatus.SUCCESS)
            }
            FinishStatus.PARTIAL -> {
                feedback.notify(summary.ifBlank { "任务部分完成" }, FeedbackCategory.FINAL_RESULT)
                session.finishWith(STATUS_FINISHED_PARTIAL, reply = summary, finishStatus = FinishStatus.PARTIAL)
            }
            FinishStatus.BLOCKED -> {
                val reason = summary.ifBlank { "任务受阻无法继续" }
                feedback.notify(reason, FeedbackCategory.ERROR)
                session.finishWith(STATUS_FINISHED_BLOCKED, reply = summary, blockedReason = reason, finishStatus = FinishStatus.BLOCKED)
            }
        }
    }

    private fun evaluateGuardrails(action: AgentAction, after: UiSnapshot, session: AgentLoopSession): AgentStepResolution? =
        when (val outcome = session.guardrails.evaluateBeforeExecute(action, after, session.originalGoal)) {
            is GuardOutcome.RequestConfirmation -> {
                feedback.notify(outcome.question, FeedbackCategory.ASK_USER)
                AgentStepResolution.Terminate(
                    session.finishWith(STATUS_ASK_USER, reply = outcome.question),
                )
            }
            is GuardOutcome.DeclinedIrreversible -> {
                val message = "已按你的回复取消${outcome.category.label}操作，任务终止。"
                feedback.notify(message, FeedbackCategory.FINAL_RESULT)
                AgentStepResolution.Terminate(
                    session.finishWith(
                        STATUS_BLOCKED_DECISION,
                        reply = message,
                        blockedReason = outcome.reason,
                    ),
                )
            }
            is GuardOutcome.BlockRiskImmediate -> {
                feedback.notify(outcome.feedbackMessage, FeedbackCategory.RISK_PAUSE)
                AgentStepResolution.Terminate(
                    session.finishWith(
                        STATUS_BLOCKED_RISK,
                        reply = outcome.feedbackMessage,
                        blockedReason = outcome.reason,
                        handoffKind = outcome.handoffKind,
                    ),
                )
            }
            is GuardOutcome.BlockRecoverable -> {
                session.guardBlocks++
                session.lastStepWasBlocked = true
                session.lastOutcomeTier = StepOutcomeTier.NO_CHANGE
                session.pendingGuardBlock = outcome
                session.lastActionSummary = "已拦截 ${ActionChaining.formatAction(action)}：${outcome.reason}"
                session.lastScreenChanged = false
                if (session.guardBlocks >= config.stuckThreshold) {
                    feedback.notify("任务受阻：${outcome.reason}", FeedbackCategory.ERROR)
                    val handoffKind = outcome.handoffKind ?: if (outcome.terminalStatus == STATUS_BLOCKED_RISK) {
                        RiskHandoffKind.inferFromText(outcome.feedbackMessage)
                    } else {
                        null
                    }
                    AgentStepResolution.Terminate(
                        session.finishWith(
                            outcome.terminalStatus,
                            reply = if (handoffKind != null) outcome.feedbackMessage else "",
                            blockedReason = outcome.reason,
                            handoffKind = handoffKind,
                        ),
                    )
                } else {
                    feedback.notify(outcome.feedbackMessage, FeedbackCategory.STEP_PROGRESS)
                    AgentStepResolution.Continue
                }
            }
            GuardOutcome.Allow -> null
        }

    fun executeActionChain(
        goal: String,
        resolvedActions: List<AgentAction>,
        decision: Decision,
        frame: AgentFrame,
        afterFirst: UiSnapshot,
        session: AgentLoopSession,
    ): AgentStepResolution {
        val chainLimit = ActionParser.MAX_CHAIN_ACTIONS
        val truncatedTo = chainLimit.takeIf { resolvedActions.size > chainLimit }
        val boundedActions = resolvedActions.take(chainLimit)
        val expectedPackage = afterFirst.foregroundPackage
        val priorChain = mutableListOf<AgentAction>()
        val chainSummaries = mutableListOf<String>()
        var abortReason: String? = null
        session.lastChainRawTailAction = null
        session.lastChainTailAction = null
        session.lastChainTextUnverified = false

        for ((index, action) in boundedActions.withIndex()) {
            when (
                val outcome = runChainStep(
                    goal = goal,
                    stepIndex = index,
                    action = action,
                    expectedPackage = expectedPackage,
                    afterFirst = afterFirst,
                    priorChain = priorChain,
                    chainSummaries = chainSummaries,
                    decision = decision,
                    session = session,
                )
            ) {
                ChainStepOutcome.Executed -> Unit
                is ChainStepOutcome.AbortAndReadback -> {
                    abortReason = outcome.reason
                    break
                }
                is ChainStepOutcome.ResolveStep -> return outcome.resolution
            }
        }

        session.lastActionSummary = ActionChaining.buildChainSummary(chainSummaries, abortReason, truncatedTo)
        onStepSnapshot?.invoke(session.executed.size, session.notebook.snapshot())
        feedback.notify(decision.thought.ifBlank { "已完成第${session.executed.size}步" }, FeedbackCategory.STEP_PROGRESS)
        return observationRuntime.waitAndCheckStuck(frame, session)
    }

    private fun runChainStep(
        goal: String,
        stepIndex: Int,
        action: AgentAction,
        expectedPackage: String,
        afterFirst: UiSnapshot,
        priorChain: MutableList<AgentAction>,
        chainSummaries: MutableList<String>,
        decision: Decision,
        session: AgentLoopSession,
    ): ChainStepOutcome {
        if (stop.isStopped()) return ChainStepOutcome.ResolveStep(AgentStepResolution.Terminate(session.finishWith(STATUS_STOPPED)))
        val stepSnap = if (stepIndex == 0) afterFirst else observer.snapshot()
        val stepRisk = stepSnap.copy(
            suspiciousText = ActionChaining.textOf(action),
            suspiciousTextIsTypedInput = action is AgentAction.Type,
        )
        observationRuntime.checkRiskPause(stepRisk, session, deferDeleteLabel = true, action = action)
            ?.let { return ChainStepOutcome.ResolveStep(AgentStepResolution.Terminate(it)) }

        ActionChaining.checkMidChainTransition(stepIndex, action, expectedPackage, stepSnap, priorChain)?.let {
            return ChainStepOutcome.AbortAndReadback(it)
        }
        if (action is AgentAction.Finish) {
            val resolution = verifyAndFinishOrContinue(
                goal, action, decision, session, inChainAfterProgress = priorChain.isNotEmpty(),
            )
            if (resolution == AgentStepResolution.Continue && priorChain.isNotEmpty()) {
                return ChainStepOutcome.AbortAndReadback(session.lastToolOutput.orEmpty())
            }
            return ChainStepOutcome.ResolveStep(resolution)
        }

        val resolved = SemanticActionResolver.resolve(action, toolbox)
        val effectiveAction = when (resolved) {
            is SemanticResolution.Resolved -> resolved.action
            is SemanticResolution.Failed -> return handleRecoverableActionError(action, resolved.error, stepIndex, session)
        }

        evaluateGuardrails(effectiveAction, stepSnap, session)?.let { guardResolution ->
            return handleGuardResolution(guardResolution, stepIndex, session)
        }

        session.avoidGuard.evaluateBeforeExecute(action, effectiveAction, stepSnap.foregroundPackage)?.let { intercept ->
            return handleAvoidIntercept(action, intercept, stepIndex, session)
        }

        val result = actuator.execute(effectiveAction)
        if (!result.ok) return handleExecutionFailure(action, effectiveAction, result, stepIndex, session)

        recordExecuted(action, resolved, result, stepSnap, session)
        priorChain += effectiveAction
        chainSummaries += ActionChaining.buildExecutedSummary(effectiveAction, result)
        if (stop.isStopped()) return ChainStepOutcome.ResolveStep(AgentStepResolution.Terminate(session.finishWith(STATUS_STOPPED)))
        return ChainStepOutcome.Executed
    }

    private fun handleExecutionFailure(
        action: AgentAction,
        effectiveAction: AgentAction,
        result: ExecutionResult,
        stepIndex: Int,
        session: AgentLoopSession,
    ): ChainStepOutcome {
        val typedError = result.error
        val retryable = typedError?.retryable ?: (effectiveAction is AgentAction.Launch)
        if (stop.isStopped() || !retryable) {
            return ChainStepOutcome.ResolveStep(AgentStepResolution.Terminate(failureResult(result, session)))
        }
        val error = typedError ?: ActionError(
            code = ActionErrorCode.LAUNCH_FAILED,
            message = "启动应用失败：${result.reason}",
            hint = "请核对本机已安装应用包名，或调用 list_apps 查询，若确实未安装请用 finish 告知用户",
            retryable = true,
        )
        return handleRecoverableActionError(action, error, stepIndex, session)
    }

    private fun recordExecuted(
        action: AgentAction,
        resolved: SemanticResolution.Resolved,
        result: ExecutionResult,
        stepSnap: UiSnapshot,
        session: AgentLoopSession,
    ) {
        val effectiveAction = resolved.action
        session.guardBlocks = 0
        session.lastStepWasBlocked = false
        session.pendingGuardBlock = null
        session.pendingPrematureFinishReason = null
        if (effectiveAction is AgentAction.Swipe) session.executedSwipes++
        if (FinishConsistencyVerifier.isSortOrFilterAction(action, resolved, stepSnap)) session.hasSortedOrFiltered = true
        if (effectiveAction !is AgentAction.Wait) session.lastExecutedAction = effectiveAction
        updateTextVerificationState(effectiveAction, result, session)
        session.guardrails.recordExecuted(effectiveAction, result, stepSnap)
        session.executed += effectiveAction
        session.lastChainRawTailAction = action
        session.lastChainTailAction = effectiveAction
    }

    private fun updateTextVerificationState(action: AgentAction, result: ExecutionResult, session: AgentLoopSession) {
        if (action is AgentAction.Type) {
            if (!result.textCommitted) {
                session.hasUnverifiedTextInput = true
                session.lastChainTextUnverified = true
                session.hasUnsubmittedTypedDraft = false
            } else {
                session.hasUnverifiedTextInput = false
                session.hasUnsubmittedTypedDraft = !action.submit
            }
        } else if (action !is AgentAction.Wait) {
            session.hasUnsubmittedTypedDraft = false
        }
    }

    private fun handleAvoidIntercept(
        rawAction: AgentAction,
        intercept: AvoidIntercept,
        stepIndex: Int,
        session: AgentLoopSession,
    ): ChainStepOutcome {
        session.guardBlocks++
        session.lastStepWasBlocked = true
        session.lastOutcomeTier = StepOutcomeTier.NO_CHANGE
        session.explicitImageRequested = true
        session.lastToolOutput = intercept.switchGuidance
        session.lastActionSummary = intercept.switchGuidance
        session.lastScreenChanged = false
        session.ledger.recordStep(rawAction, session.currentSourceLabel, ActionChaining.formatAction(rawAction), intercept.switchGuidance, StepOutcomeTier.NO_CHANGE, session.pendingStepAddedNotes)
        session.pendingStepAddedNotes = emptyList()
        val stepRes = if (session.guardBlocks >= config.stuckThreshold) {
            feedback.notify("任务受阻：${intercept.displayRule}", FeedbackCategory.ERROR)
            AgentStepResolution.Terminate(session.finishWith(STATUS_STOPPED_STUCK, blockedReason = intercept.displayRule))
        } else {
            feedback.notify(intercept.switchGuidance, FeedbackCategory.STEP_PROGRESS)
            AgentStepResolution.Continue
        }
        return handleGuardResolution(stepRes, stepIndex, session)
    }

    private fun handleRecoverableActionError(
        rawAction: AgentAction,
        error: ActionError,
        stepIndex: Int,
        session: AgentLoopSession,
    ): ChainStepOutcome {
        session.guardBlocks++
        session.lastStepWasBlocked = true
        session.lastOutcomeTier = StepOutcomeTier.NO_CHANGE
        if (error.code == ActionErrorCode.TARGET_NOT_FOUND) session.explicitImageRequested = true
        if (error.hint.isNotBlank()) session.lastToolOutput = error.hint
        val summary = if (error.hint.isNotBlank()) "${error.message}（${error.hint}）" else error.message
        session.lastActionSummary = summary
        session.lastScreenChanged = false
        session.ledger.recordStep(rawAction, session.currentSourceLabel, ActionChaining.formatAction(rawAction), summary, StepOutcomeTier.NO_CHANGE, session.pendingStepAddedNotes)
        session.pendingStepAddedNotes = emptyList()
        val stepRes = if (session.guardBlocks >= config.stuckThreshold) {
            feedback.notify("任务受阻：${error.message}", FeedbackCategory.ERROR)
            AgentStepResolution.Terminate(session.finishWith(STATUS_BLOCKED_EXECUTION, blockedReason = error.message))
        } else {
            AgentStepResolution.Continue
        }
        return handleGuardResolution(stepRes, stepIndex, session)
    }

    private fun handleGuardResolution(resolution: AgentStepResolution, stepIndex: Int, session: AgentLoopSession): ChainStepOutcome = when {
        resolution is AgentStepResolution.Terminate -> ChainStepOutcome.ResolveStep(resolution)
        stepIndex == 0 -> ChainStepOutcome.ResolveStep(resolution)
        else -> ChainStepOutcome.AbortAndReadback(session.lastActionSummary.orEmpty())
    }

    private fun failureResult(result: ExecutionResult, session: AgentLoopSession): RunResult {
        if (stop.isStopped()) return session.finishWith(STATUS_STOPPED)
        val reason = result.reason.ifBlank { "执行失败" }
        feedback.notify("任务受阻：$reason", FeedbackCategory.ERROR)
        return session.finishWith(STATUS_BLOCKED_EXECUTION, blockedReason = result.reason)
    }
}
