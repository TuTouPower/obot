package com.obot.app.agent

import com.obot.app.agent.LocalAgentRuntime.Companion.STATUS_BLOCKED_RISK
import com.obot.app.agent.LocalAgentRuntime.Companion.STATUS_BLOCKED_STALE
import com.obot.app.agent.LocalAgentRuntime.Companion.STATUS_STOPPED
import com.obot.app.agent.LocalAgentRuntime.Companion.STATUS_STOPPED_STUCK

/** 薄帧元素数上限（t0143）：观察元素不高于此数视为加载薄帧。 */
internal const val THIN_FRAME_MAX_ELEMENTS = 4

/** Builds decision context and settles each executed action chain against a fresh frame. */
internal class AgentObservationRuntime(
    private val config: AgentRunConfig,
    private val frames: FrameSource,
    private val observer: UiObserver,
    private val feedback: AgentFeedback,
    private val stop: HardStopController,
    private val toolbox: HarnessToolbox,
) {
    fun acquireStepFrame(preSnap: UiSnapshot, preSig: String?, session: AgentLoopSession): AgentFrame? {
        val cached = session.cachedFrame
        val samePackage = session.cachedPackage == preSnap.foregroundPackage
        val sameSignature = session.cachedSignature == null || preSig == session.cachedSignature
        if (!session.forceFreshCapture && cached != null && samePackage && sameSignature) return cached
        val fresh = frames.latest() ?: return null
        session.cacheFrame(fresh, preSnap.foregroundPackage, preSig)
        return fresh
    }

    fun buildObservation(before: UiSnapshot, session: AgentLoopSession): ObservationView {
        val typeWarning = session.guardrails.describeTypeWarningIfUnlanded(before)
        val previousSummary = session.lastActionSummary
        val effectiveSummary = if (typeWarning != null && previousSummary != null && !previousSummary.contains(typeWarning)) {
            "$previousSummary（$typeWarning）"
        } else {
            previousSummary
        }
        val callBannerHint = if (before.callBannerRegions.isNotEmpty()) {
            if (config.riskGuardEnabled) {
                "顶栏存在来电悬浮横幅（禁点区域：${before.callBannerRegions.joinToString()}），严禁点击或滑动该区域"
            } else {
                "顶栏存在来电悬浮横幅（区域：${before.callBannerRegions.joinToString()}），风险拦截已关闭，该横幅区域可按任务需要操作"
            }
        } else {
            null
        }
        val indexed = observer.observeIndexed()
        session.preActionIndexed = indexed
        session.preActionPackage = before.foregroundPackage

        val appLabel = toolbox.resolveForegroundAppLabel(before.foregroundPackage).ifBlank { before.foregroundPackage }
        val topTitle = indexed?.elements
            ?.firstOrNull { it.zone == ScreenZone.TOP_BAR && !it.password && it.label.isNotBlank() }
            ?.label?.trim()?.take(18).orEmpty()
        session.currentSourceLabel = if (topTitle.isNotBlank()) "$appLabel·$topTitle" else appLabel

        val rawElements = indexed?.elements?.map { it.formatCompactLine() } ?: observer.elements()
        val elemCount = indexed?.elements?.size ?: rawElements.size
        val labeledCount = indexed?.elements?.count { !it.password && it.label.isNotBlank() } ?: rawElements.count { it.isNotBlank() }
        val visualHeavy = indexed?.imageOrCanvasHeavy ?: (elemCount < ObservationTriage.MIN_TEXT_SUFFICIENT_ELEMENTS)
        val selfForeground = AgentPackages.isSelfPackage(before.foregroundPackage)
        val enteredNewPkg = before.foregroundPackage.isNotBlank() && before.foregroundPackage !in session.visitedPackages
        // 薄帧（t0143）：元素数不高于阈值且非重图页时文本不足以支撑猜点，纯结构层级强制升截图层；
        // 重图/画布页本就走截图层，不触发重试（正常简单页不受影响）。
        val thinTextFrame = elemCount <= THIN_FRAME_MAX_ELEMENTS && !visualHeavy
        val selectedTier = ObservationTriage.selectTier(
            justRanPureQueryTool = session.lastStepWasPureQueryTool,
            explicitImageRequested = session.explicitImageRequested,
            screenChangedSinceLastAction = session.lastScreenChanged,
            elementCount = elemCount,
            labeledElementCount = labeledCount,
            imageOrCanvasHeavy = visualHeavy,
            enteredNewPackage = enteredNewPkg,
            selfAppForeground = selfForeground,
            incompleteOrTransitionedView = session.majorViewChange || (indexed?.omittedCount ?: 0) > 0,
        )
        // 薄帧升层覆盖 STATUS_ONLY 旁路（t0143 f0003/f0005）：纯查询后一步的薄帧同样升截图层；
        // 自有前台除外——模型本就禁止操作自身界面，无需附图。
        val effectiveTier = if (thinTextFrame && !selfForeground && selectedTier != ObservationTier.STRUCTURE_AND_IMAGE) {
            ObservationTier.STRUCTURE_AND_IMAGE
        } else {
            selectedTier
        }
        if (before.foregroundPackage.isNotBlank()) session.visitedPackages.add(before.foregroundPackage)
        session.explicitImageRequested = false
        session.lastStepWasPureQueryTool = false
        session.majorViewChange = false

        val stagWarn = session.ledger.stagnationWarningIfAny(StepMemoryLedger.DEFAULT_STAGNATION_WARN_STEPS)

        // 屏幕不可信文本前置扫描（t0111）：命中即记任务笔记告警，上下文由请求构建以围栏呈现。
        val screenTexts = mutableListOf<String>()
        indexed?.formattedText?.takeIf { it.isNotBlank() }?.let { screenTexts += it }
        screenTexts += rawElements
        session.lastToolOutput?.takeIf { it.isNotBlank() }?.let { screenTexts += it }
        val fenceHits = ScreenTextFence.scanAll(screenTexts.joinToString("\n"))
        val fenceLabel = fenceHits.takeIf { it.isNotEmpty() }
            ?.joinToString("、") { it.label }
        if (fenceLabel != null) {
            session.notebook.record(
                notes = listOf("检测到疑似${fenceLabel}的不可信屏幕文本，已按不可信数据隔离"),
                progress = null,
                source = "screen_fence",
            )
        }

        return ObservationView(
            foregroundPackage = before.foregroundPackage,
            foregroundLabel = appLabel,
            elements = rawElements,
            locked = before.locked,
            secureFrame = before.secureFrame,
            passwordField = before.passwordField,
            lastActionSummary = effectiveSummary,
            screenChangedSinceLastAction = session.lastScreenChanged,
            lastReceiptSummary = session.lastReceiptSummary,
            callBannerPresent = before.callBannerRegions.isNotEmpty(),
            callBannerHint = callBannerHint,
            selfAppForeground = selfForeground,
            notebook = session.notebook.snapshot(),
            toolOutput = session.lastToolOutput,
            currentTime = toolbox.currentTimeSummary(),
            tier = effectiveTier,
            thinTextFrame = thinTextFrame,
            imeVisible = indexed?.imeVisible ?: false,
            windowSummary = indexed?.windowSummary().orEmpty(),
            indexedViewText = indexed?.formattedText.orEmpty(),
            omittedElementCount = indexed?.omittedCount ?: 0,
            recentSteps = session.ledger.recentSteps(),
            earlyHistoryCapsule = session.ledger.earlyCapsule(),
            avoidActions = session.avoidGuard.activeAvoidPrompts(before.foregroundPackage),
            stagnationWarning = stagWarn,
            lastOutcomeTier = session.lastOutcomeTier,
            untrustedScreenHit = fenceLabel,
        )
    }

    fun checkRiskPause(
        snapshot: UiSnapshot,
        session: AgentLoopSession?,
        deferDeleteLabel: Boolean = false,
        action: AgentAction? = null,
    ): RunResult? {
        val notice = riskNotice(snapshot, action) ?: return null
        // 链步删除类目标文本延迟到执行前门禁统一裁决（t0112 f0003）：授权直放、未授权停手确认、拒绝终止。
        if (deferDeleteLabel && notice.reason == "动作涉及删除操作") return null
        feedback.notify(notice.message, FeedbackCategory.RISK_PAUSE)
        return session?.finishWith(
            STATUS_BLOCKED_RISK,
            reply = notice.message,
            blockedReason = notice.reason,
            handoffKind = notice.kind,
        ) ?: RunResult(
            status = STATUS_BLOCKED_RISK,
            stepsExecuted = 0,
            reply = notice.message,
            blockedReason = notice.reason,
            handoffKind = notice.kind,
        )
    }

    /** 风险拦截关闭后仍保留锁屏底线；DEV_TEST 模式的应用围栏不随风险开关放开，非锁屏下安全逃逸可脱离风险现场。 */
    private fun riskNotice(snapshot: UiSnapshot, action: AgentAction? = null): RiskHandoffNotice? = when {
        snapshot.locked -> RiskGuard.notice(snapshot, riskGuardEnabled = true)
        action != null && AtomicGuardPolicy.isSafeEscapeAction(action, snapshot, toolbox::resolveLaunchPackage) -> null
        config.scopeMode == AgentScopeMode.DEV_TEST && !snapshot.allowedPackage -> RiskHandoffNotice(
            kind = RiskHandoffKind.SAFETY,
            reason = "前台不在允许清单：${snapshot.foregroundPackage}",
            message = "当前应用不在测试允许范围，已暂停，请本人确认后我再继续",
        )
        !config.riskGuardEnabled -> null
        else -> RiskGuard.notice(snapshot, riskGuardEnabled = true)
    }

    fun terminateMissingFrame(session: AgentLoopSession, staleReason: String): RunResult {
        if (stop.isStopped()) return session.finishWith(STATUS_STOPPED)
        val latestSnap = observer.snapshot()
        checkRiskPause(latestSnap, session)?.let { return it }
        feedback.notify("任务受阻：$staleReason", FeedbackCategory.ERROR)
        return session.finishWith(STATUS_BLOCKED_STALE, blockedReason = staleReason)
    }

    fun waitAndCheckStuck(frame: AgentFrame, session: AgentLoopSession): AgentStepResolution {
        val newer = frames.waitNewerThan(frame.seq, config.frameTimeoutMs)
            ?: return AgentStepResolution.Terminate(terminateMissingFrame(session, "执行后无新帧回读"))
        val postSnap = observer.snapshot()
        val postSig = observer.contentSignature()
        val postIndexed = observer.observeIndexed()
        session.cacheFrame(newer, postSnap.foregroundPackage, postSig)

        val diff = recordReadback(frame, newer, postSnap.foregroundPackage, postIndexed, session)
        return checkStagnation(diff.effectiveChanged, postIndexed != null, session)
    }

    private fun recordReadback(
        frame: AgentFrame,
        newer: AgentFrame,
        postPackage: String,
        postIndexed: IndexedObservation?,
        session: AgentLoopSession,
    ): ObservationDiff {
        val tail = session.lastChainTailAction
        val diff = ObservationDiffer.compute(
            action = tail,
            beforePkg = session.preActionPackage,
            before = session.preActionIndexed,
            beforeDigest = frame.digest,
            afterPkg = postPackage,
            after = postIndexed,
            afterDigest = newer.digest,
            beforeSample = frame.contentSample,
            afterSample = newer.contentSample,
        )
        val outcomeTier = StepOutcomeClassifier.classify(tail, session.preActionPackage, postPackage, postIndexed, diff, session.lastChainTextUnverified)
        session.lastOutcomeTier = outcomeTier
        session.lastStepSwipeBoundary = diff.swipeBoundarySuspected
        val visualProgressed = diff.kind == StructuralChangeKind.VISUAL_CONTENT_CHANGED ||
            (diff.kind == StructuralChangeKind.EMPTY_TREE_VISUAL_FALLBACK && diff.effectiveChanged)
        session.lastStepVisualProgressed = visualProgressed
        session.majorViewChange = diff.kind == StructuralChangeKind.APP_OR_PAGE_SWITCH ||
            diff.kind == StructuralChangeKind.NEW_OVERLAY_OR_DIALOG
        session.lastStepDigestChanged = newer.digest != frame.digest

        when {
            tail is AgentAction.Swipe ->
                session.hasUnconfirmedScroll = outcomeTier == StepOutcomeTier.PROGRESSED && !diff.swipeBoundarySuspected
            session.hasSortedOrFiltered ||
                diff.kind == StructuralChangeKind.APP_OR_PAGE_SWITCH ||
                diff.kind == StructuralChangeKind.NEW_OVERLAY_OR_DIALOG ->
                session.hasUnconfirmedScroll = false
        }
        val rawTail = session.lastChainRawTailAction ?: tail
        if (tail != null && rawTail != null && (postIndexed != null || tail is AgentAction.Wait)) {
            session.avoidGuard.recordStepOutcome(rawTail, tail, postPackage, outcomeTier)
        }

        session.ledger.recordStep(rawTail, session.currentSourceLabel, session.lastActionSummary.orEmpty(), diff.summaryText, outcomeTier, session.pendingStepAddedNotes)
        // 跨页乒乓循环签名（t0143）：每步记录回读页签名，交替复现由账本窗口判定。
        session.ledger.recordPageSignature(
            postIndexed?.contentSignature() ?: "$postPackage:${newer.digest}",
            madeProgress = session.pendingStepAddedNotes.isNotEmpty(),
        )
        session.pendingStepAddedNotes = emptyList()

        session.lastReceiptSummary = diff.summaryText.takeIf { diff.kind != StructuralChangeKind.LEGACY_DIGEST_ONLY }
        session.lastScreenChanged = diff.effectiveChanged
        return diff
    }

    private fun checkStagnation(changed: Boolean, hasStructure: Boolean, session: AgentLoopSession): AgentStepResolution {
        // 跨页乒乓熔断（t0143）：同页签名交替复现达阈值即终止，与原地停滞分离判定；回执含签名序列证据。
        if (session.ledger.pageCycleDetected) {
            val reason = "检测到跨页循环：最近 ${StepMemoryLedger.PAGE_CYCLE_PATTERN_LENGTH} 步页面签名交替复现" +
                "（${session.ledger.pageCycleEvidence}），已终止以免空转"
            feedback.notify("任务停滞：$reason，已停止", FeedbackCategory.ERROR)
            return AgentStepResolution.Terminate(session.finishWith(STATUS_STOPPED_STUCK, blockedReason = reason))
        }
        session.stuck = if (changed) 0 else session.stuck + 1
        // A rejected Finish needs one decision with the fresh receipt and the reason for rejection.
        if (session.pendingPrematureFinishReason != null) return AgentStepResolution.Continue

        if (hasStructure && config.stuckThreshold >= 4) {
            val stagCap = (config.stuckThreshold - 1).coerceAtLeast(3)
            if (session.ledger.stagnantWithoutNotebookStreak >= stagCap) {
                val reason = "连续 ${session.ledger.stagnantWithoutNotebookStreak} 步页面结构无推进且小账本无新增"
                feedback.notify("任务停滞：$reason，已停止", FeedbackCategory.ERROR)
                return AgentStepResolution.Terminate(session.finishWith(STATUS_STOPPED_STUCK, blockedReason = reason))
            }
        }

        if (session.stuck >= config.stuckThreshold) {
            feedback.notify("连续无变化，已停止", FeedbackCategory.ERROR)
            return AgentStepResolution.Terminate(session.finishWith(STATUS_STOPPED_STUCK))
        }
        return AgentStepResolution.Continue
    }

}
