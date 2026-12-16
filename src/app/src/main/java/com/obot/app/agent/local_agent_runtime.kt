package com.obot.app.agent

/**
 * On-device observation → decision → safety/anti-repeat re-check → execution → structural-diff & 4-tier readback loop.
 * Pure Kotlin so JVM tests drive the exact loop the App wires to frames, VLM and HID.
 */
internal class LocalAgentRuntime(
    private val config: AgentRunConfig,
    private val frames: FrameSource,
    private val observer: UiObserver,
    private val decider: Decider,
    private val actuator: Actuator,
    private val feedback: AgentFeedback,
    private val stop: HardStopController,
    private val memory: () -> List<String> = { emptyList() },
    onStepSnapshot: ((Int, NotebookSnapshot) -> Unit)? = null,
    private val toolbox: HarnessToolbox = object : HarnessToolbox {},
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val runtimeLog: RuntimeLogSink? = null,
) {
    private val observationRuntime = AgentObservationRuntime(config, frames, observer, feedback, stop, toolbox)
    private val actionChain = AgentActionChain(config, observer, actuator, feedback, stop, toolbox, onStepSnapshot, observationRuntime)
    private var logTaskId: String? = null
    private var loggedBlockedStep: Int = -1

    fun run(goal: String): RunResult {
        val startedAtMs = clockMs()
        logTaskId = runtimeLog?.start(goal, startedAtMs)
        val session = AgentLoopSession(config.riskGuardEnabled, toolbox::resolveLaunchPackage).also { it.originalGoal = goal }
        return try {
            val result = runLoop(goal, session)
            val withLog = logTaskId?.let { result.copy(runtimeLogId = it) } ?: result
            logTaskId?.let { taskId ->
                runtimeLog?.finish(taskId, withLog, session.logSnapshot(), clockMs())
            }
            withLog
        } catch (error: Exception) {
            logTaskId?.let { taskId ->
                runtimeLog?.fail(taskId, error, session.logSnapshot(), clockMs())
            }
            throw error
        }
    }

    private fun runLoop(goal: String, session: AgentLoopSession): RunResult {
        if (goal.isBlank()) {
            feedback.notify("任务为空", FeedbackCategory.ERROR)
            return RunResult(STATUS_BLOCKED_GOAL, blockedReason = "任务为空")
        }

        val intent = IntentFastPath.resolve(goal)
        if (intent != null) {
            val fastResult = runFastPath(intent, goal)
            if (fastResult.status == STATUS_BLOCKED_RISK || fastResult.status == STATUS_BLOCKED_EXECUTION) {
                recordBlocked(1, "fast_path", fastResult.blockedReason.ifBlank { fastResult.status }, null, null)
            }
            return fastResult
        }

        val startedAtMs = clockMs()
        val enforceTime = config.limitMode == ExecutionLimitMode.TIME || config.limitMode == ExecutionLimitMode.BOTH
        val stepCap = if (config.limitMode == ExecutionLimitMode.TIME) AgentConfig.MAX_STEPS_LIMIT else config.maxSteps
        var actionStep = 1
        while (actionStep <= stepCap && !stop.isStopped()) {
            if (enforceTime && clockMs() - startedAtMs >= config.maxDurationMs) {
                feedback.notify("已达时间上限，任务停止", FeedbackCategory.ERROR)
                return session.finishWith(STATUS_MAX_TIME, blockedReason = "已达时间上限")
            }
            when (val resolution = runSingleStep(goal, actionStep, session)) {
                is AgentStepResolution.Terminate -> {
                    if (loggedBlockedStep != actionStep && !isNormalTerminalStatus(resolution.result.status)) {
                        recordBlocked(
                            actionStep,
                            "terminal",
                            resolution.result.blockedReason.ifBlank { resolution.result.status },
                            null,
                            null,
                        )
                    }
                    return resolution.result
                }
                AgentStepResolution.RetryTransientTransition -> continue
                AgentStepResolution.Continue -> actionStep++
            }
        }
        return finishLoopExhausted(session)
    }

    private fun runSingleStep(goal: String, step: Int, session: AgentLoopSession): AgentStepResolution {
        val preSnap = observer.snapshot()
        observationRuntime.checkRiskPause(preSnap, session)?.let { result ->
            recordBlocked(step, "risk_pause", result.blockedReason, preSnap, session.cachedFrame ?: frames.latest())
            return AgentStepResolution.Terminate(result)
        }
        val preSig = observer.contentSignature()
        val frame = observationRuntime.acquireStepFrame(preSnap, preSig, session)
            ?: return AgentStepResolution.Terminate(observationRuntime.terminateMissingFrame(session, "无可用屏幕帧"))
        val before = observer.snapshot()
        observationRuntime.checkRiskPause(before, session)?.let { result ->
            recordBlocked(step, "risk_pause", result.blockedReason, before, session.cachedFrame ?: frame)
            return AgentStepResolution.Terminate(result)
        }
        if (before.foregroundPackage != preSnap.foregroundPackage) {
            session.invalidateCachedFrame()
            val refetched = observationRuntime.acquireStepFrame(before, observer.contentSignature(), session)
                ?: return AgentStepResolution.Terminate(observationRuntime.terminateMissingFrame(session, "无可用屏幕帧"))
            return decideAndExecuteOnFrame(goal, step, refetched, before, session)
        }
        return decideAndExecuteOnFrame(goal, step, frame, before, session)
    }

    private fun decideAndExecuteOnFrame(
        goal: String,
        step: Int,
        frame: AgentFrame,
        before: UiSnapshot,
        session: AgentLoopSession,
    ): AgentStepResolution {
        // 薄帧（t0143）：观察层已强制截图层级，模型凭截图而非稀疏文本猜点；不在回路重试取帧，
        // 避免破坏稳态帧复用经济性，持续薄帧由停滞/循环熔断兜底收尾。
        val observation = observationRuntime.buildObservation(before, session)
        val decision = decider.decide(goal, frame, observation, memory(), step)
        logTaskId?.let { taskId ->
            runtimeLog?.step(taskId, step, frame, observation, decision, session.logSnapshot(), toolbox.enabledTools())
        }
        if (stop.isStopped()) return AgentStepResolution.Terminate(session.finishWith(STATUS_STOPPED))

        checkDecisionValidity(decision, frame, before, session)?.let { return it }

        val after = observer.snapshot()
        resolveAfterSnapshot(before, after, session)?.let { return it }

        if (decision.requestImage) session.explicitImageRequested = true
        session.pendingStepAddedNotes = session.notebook.record(
            notes = decision.notes,
            progress = decision.progress,
            step = step,
            source = session.currentSourceLabel,
        )

        decision.askUser?.let { question ->
            feedback.notify(question, FeedbackCategory.ASK_USER)
            return AgentStepResolution.Terminate(session.finishWith(STATUS_ASK_USER, reply = question))
        }
        val resolvedActions = decision.resolvedActions()
        if (resolvedActions.isEmpty()) {
            feedback.notify("任务受阻：模型未给出动作", FeedbackCategory.ERROR)
            return AgentStepResolution.Terminate(session.finishWith(STATUS_BLOCKED_DECISION, blockedReason = "模型未给出动作"))
        }
        val firstAction = resolvedActions.first()
        if (firstAction is AgentAction.Finish) {
            return actionChain.verifyAndFinishOrContinue(goal, firstAction, decision, session)
        }
        if (firstAction == AgentAction.RequestImage) return executeRequestImageSkill(session)
        if (firstAction is AgentAction.ListApps || firstAction is AgentAction.ReadScreen || firstAction is AgentAction.Remember) {
            return executePureHarnessSkill(firstAction, session)
        }
        session.consecutiveToolCalls = 0
        session.lastStepWasPureQueryTool = false
        session.lastToolOutput = null
        return actionChain.executeActionChain(goal, resolvedActions, decision, frame, after, session)
    }

    private fun executeRequestImageSkill(session: AgentLoopSession): AgentStepResolution {
        session.consecutiveToolCalls++
        if (session.consecutiveToolCalls > MAX_CONSECUTIVE_TOOL_CALLS) {
            session.lastToolOutput = "连续请求辅助工具次数过多，请基于当前信息直接执行动作或用 finish 回答用户"
            session.lastActionSummary = "连续辅助请求过多，已提示直接执行下一步"
            session.lastStepWasPureQueryTool = false
            return AgentStepResolution.Continue
        }
        session.stuck = 0
        session.explicitImageRequested = true
        session.lastStepWasPureQueryTool = false
        session.lastToolOutput = "已附带当前屏幕截图，请结合图像与控件编号继续决策"
        session.lastActionSummary = "request_image 已执行并附带当前画面截图"
        feedback.notify(session.lastActionSummary.orEmpty(), FeedbackCategory.STEP_PROGRESS)
        return AgentStepResolution.Continue
    }

    private fun executePureHarnessSkill(action: AgentAction, session: AgentLoopSession): AgentStepResolution {
        session.consecutiveToolCalls++
        if (session.consecutiveToolCalls > MAX_CONSECUTIVE_TOOL_CALLS) {
            session.lastToolOutput = "连续调用查询工具次数过多，请基于已有信息直接执行点击/启动动作或用 finish 回答用户"
            session.lastActionSummary = "连续查询过多，已提示直接执行下一步"
            session.lastStepWasPureQueryTool = false
            return AgentStepResolution.Continue
        }
        val output = when (action) {
            is AgentAction.ListApps -> toolbox.listApps(action.query)
            AgentAction.ReadScreen -> toolbox.readScreen()
            is AgentAction.Remember -> toolbox.remember(action.key, action.value)
            else -> ""
        }
        session.stuck = 0
        session.lastStepWasPureQueryTool = true
        if (action is AgentAction.ReadScreen && session.preActionIndexed?.imageOrCanvasHeavy == true) {
            session.explicitImageRequested = true
        }
        session.lastToolOutput = output.ifBlank { "（无返回内容）" }
        session.lastActionSummary = "${ActionChaining.formatAction(action)} 已执行并回传结果"
        session.lastReceiptSummary = null
        session.lastScreenChanged = null
        feedback.notify(session.lastActionSummary.orEmpty(), FeedbackCategory.STEP_PROGRESS)
        return AgentStepResolution.Continue
    }

    private fun checkDecisionValidity(
        decision: Decision,
        frame: AgentFrame,
        snapshot: UiSnapshot,
        session: AgentLoopSession,
    ): AgentStepResolution? {
        if (decision.error != null) {
            if (decision.error == VlmClient.ERROR_NON_MULTIMODAL) {
                feedback.notify(VlmClient.NON_MULTIMODAL_MESSAGE, FeedbackCategory.ERROR)
                return AgentStepResolution.Terminate(
                    session.finishWith(LocalAgentRuntime.STATUS_BLOCKED_NON_MULTIMODAL, blockedReason = VlmClient.NON_MULTIMODAL_MESSAGE),
                )
            }
            session.stuck++
            decision.actionError?.hint?.takeIf { it.isNotBlank() }?.let { session.lastToolOutput = it }
            if (session.stuck >= config.stuckThreshold) {
                val message = when {
                    decision.error == "transport" -> "模型请求超时或网络连接中断，已停止"
                    decision.error.startsWith("http_") -> "模型服务返回异常（${decision.error}），已停止"
                    else -> "模型连续解析失败，已停止"
                }
                feedback.notify(message, FeedbackCategory.ERROR)
                return AgentStepResolution.Terminate(session.finishWith(STATUS_STOPPED_STUCK, blockedReason = decision.error))
            }
            return AgentStepResolution.Continue
        }
        if (decision.risk && config.riskGuardEnabled) {
            val notice = RiskGuard.noticeForModelRisk(
                reply = decision.reply,
                riskKind = decision.riskKind,
                thought = decision.thought,
                snapshot = snapshot,
            )
            feedback.notify(notice.message, FeedbackCategory.RISK_PAUSE)
            return AgentStepResolution.Terminate(
                session.finishWith(
                    STATUS_BLOCKED_RISK,
                    reply = notice.message,
                    blockedReason = notice.reason,
                    handoffKind = notice.kind,
                ),
            )
        }
        if (decision.frameSeq == null || decision.frameSeq != frame.seq) {
            val reason = if (decision.frameSeq == null) "决策缺少帧序号" else "决策帧已过期"
            feedback.notify("任务受阻：$reason", FeedbackCategory.ERROR)
            return AgentStepResolution.Terminate(session.finishWith(STATUS_BLOCKED_STALE, blockedReason = reason))
        }
        return null
    }

    private fun resolveAfterSnapshot(before: UiSnapshot, after: UiSnapshot, session: AgentLoopSession): AgentStepResolution? {
        observationRuntime.checkRiskPause(after, session)?.let { return AgentStepResolution.Terminate(it) }
        if (after.locked) {
            feedback.notify("任务受阻：前台或锁屏状态已变化", FeedbackCategory.ERROR)
            return AgentStepResolution.Terminate(session.finishWith(STATUS_BLOCKED_STALE, blockedReason = "前台或锁屏状态已变化"))
        }
        if (after.foregroundPackage != before.foregroundPackage) {
            session.invalidateCachedFrame()
            session.staleTransitions++
            if (session.staleTransitions >= config.stuckThreshold) {
                feedback.notify("任务受阻：前台或锁屏状态已变化", FeedbackCategory.ERROR)
                return AgentStepResolution.Terminate(session.finishWith(STATUS_BLOCKED_STALE, blockedReason = "前台或锁屏状态已变化"))
            }
            val fromPkg = before.foregroundPackage.ifBlank { "未知" }
            val toPkg = after.foregroundPackage.ifBlank { "未知" }
            session.lastActionSummary = "前台已从 $fromPkg 切换至 $toPkg，已丢弃旧画面决策并重新取帧"
            session.lastReceiptSummary = "已切换应用：$fromPkg -> $toPkg"
            session.lastScreenChanged = true
            return AgentStepResolution.RetryTransientTransition
        }
        session.staleTransitions = 0
        return null
    }

    private fun recordBlocked(
        step: Int,
        kind: String,
        reason: String,
        snapshot: UiSnapshot?,
        frame: AgentFrame?,
    ) {
        val taskId = logTaskId ?: return
        loggedBlockedStep = step
        runtimeLog?.blocked(taskId, step, kind, reason, snapshot, frame)
    }

    private fun AgentLoopSession.logSnapshot(): RuntimeStepSnapshot = RuntimeStepSnapshot(
        actionSummary = lastActionSummary,
        receiptSummary = lastReceiptSummary,
        outcomeTier = lastOutcomeTier?.name,
        screenChanged = lastScreenChanged,
        guardReason = pendingGuardBlock?.reason,
        stuckCount = stuck,
    )

    private fun finishLoopExhausted(session: AgentLoopSession): RunResult {
        if (stop.isStopped()) return session.finishWith(STATUS_STOPPED)
        session.pendingPrematureFinishReason?.let { gap ->
            val hasNotes = session.notebook.snapshot().notes.isNotEmpty()
            val status = if (hasNotes) STATUS_FINISHED_PARTIAL else STATUS_FINISHED_BLOCKED
            val finishStatus = if (hasNotes) FinishStatus.PARTIAL else FinishStatus.BLOCKED
            feedback.notify("任务未满足完成条件：$gap", FeedbackCategory.ERROR)
            return session.finishWith(status = status, blockedReason = gap, finishStatus = finishStatus)
        }
        session.pendingGuardBlock?.let { block ->
            feedback.notify("任务受阻：${block.reason}", FeedbackCategory.ERROR)
            val handoffKind = block.handoffKind ?: if (block.terminalStatus == STATUS_BLOCKED_RISK) {
                RiskHandoffKind.inferFromText(block.feedbackMessage)
            } else {
                null
            }
            return session.finishWith(
                block.terminalStatus,
                reply = if (handoffKind != null) block.feedbackMessage else "",
                blockedReason = block.reason,
                handoffKind = handoffKind,
            )
        }
        feedback.notify("已达步数上限，任务停止", FeedbackCategory.ERROR)
        return session.finishWith(STATUS_MAX_STEPS)
    }

    private fun runFastPath(intent: SystemIntent, goal: String): RunResult {
        val snap = observer.snapshot().copy(suspiciousText = goal)
        val action = when (intent) {
            is SystemIntent.Launch -> AgentAction.Launch(intent.packageName)
            is SystemIntent.DeepLink -> AgentAction.Launch(intent.uri)
            SystemIntent.Home -> AgentAction.Home
            SystemIntent.Back -> AgentAction.Back
        }
        observationRuntime.checkRiskPause(snap, null, action = action)?.let { return it }
        val result = actuator.execute(action)
        if (!result.ok && stop.isStopped()) return RunResult(STATUS_STOPPED, 0)
        val status = if (result.ok) STATUS_FINISHED else STATUS_BLOCKED_EXECUTION
        feedback.notify(
            if (result.ok) "已直达目标界面" else "直达失败：${result.reason}",
            if (result.ok) FeedbackCategory.FINAL_RESULT else FeedbackCategory.ERROR,
        )
        return RunResult(
            status = status,
            stepsExecuted = 1,
            reply = goal,
            blockedReason = result.reason,
            actions = listOf(action),
            finishStatus = if (result.ok) FinishStatus.SUCCESS else null,
        )
    }

    companion object {
        const val STATUS_FINISHED = "finished"
        const val STATUS_FINISHED_PARTIAL = "finished_partial"
        const val STATUS_FINISHED_BLOCKED = "finished_blocked"
        const val STATUS_ASK_USER = "ask_user"
        const val STATUS_BLOCKED_GOAL = "blocked_goal"
        const val STATUS_BLOCKED_RISK = "blocked_risk"
        const val STATUS_BLOCKED_STALE = "blocked_stale"
        const val STATUS_BLOCKED_DECISION = "blocked_decision"
        const val STATUS_BLOCKED_EXECUTION = "blocked_execution"
        const val STATUS_STOPPED_STUCK = "stopped_stuck"
        const val STATUS_BLOCKED_NON_MULTIMODAL = "blocked_non_multimodal"
        const val STATUS_STOPPED = "stopped"
        const val STATUS_MAX_STEPS = "max_steps"
        const val STATUS_MAX_TIME = "max_time"
        private const val MAX_CONSECUTIVE_TOOL_CALLS = 4

        /** 正常收尾终态不写 blocked/terminal 风险行，仅风险停手与异常终止写入。 */
        internal fun isNormalTerminalStatus(status: String): Boolean = status in setOf(
            STATUS_FINISHED,
            STATUS_FINISHED_PARTIAL,
            STATUS_ASK_USER,
            STATUS_MAX_STEPS,
            STATUS_MAX_TIME,
        )
    }
}
