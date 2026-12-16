package com.obot.app.agent

import okhttp3.OkHttpClient
import java.util.UUID

/** Wires the pure runtime to on-device storage, a reused VLM client and execution seams. */
internal class LocalAgentController(
    private val store: LocalAgentStore,
    private val config: AgentConfig,
    private val frames: FrameSource,
    private val observer: UiObserver,
    private val actuator: Actuator,
    private val feedback: AgentFeedback,
    httpClient: OkHttpClient = VlmClient.defaultHttpClient(),
    private val stop: HardStopController = AgentStopHub.controller(),
    private val onStepSnapshot: ((Int, NotebookSnapshot) -> Unit)? = null,
    private val extraContext: () -> List<String> = { emptyList() },
    private val toolbox: HarnessToolbox = object : HarnessToolbox {},
    private val runtimeLog: RuntimeLogSink? = null,
) {
    private val vlmClient = VlmClient(config, httpClient, stop)

    internal fun runGoalBlocking(
        goal: String,
        displayGoal: String = goal,
        source: String = TaskRecord.SOURCE_TYPED,
        wakeWord: String = "",
    ): RunResult {
        val result = runtime().run(goal)
        store.append(
            TaskRecord(
                id = UUID.randomUUID().toString(),
                goal = displayGoal.ifBlank { goal },
                status = result.status,
                reply = result.reply,
                steps = result.stepsExecuted,
                createdAtMs = System.currentTimeMillis(),
                notes = result.notes,
                noteProgress = result.noteProgress,
                source = source,
                wakeWord = wakeWord,
                blockedReason = result.blockedReason,
                handoffKind = result.handoffKind,
            ).withNoteEntries(result.noteEntries)
        )
        return result
    }

    private fun runtime(): LocalAgentRuntime = LocalAgentRuntime(
        config = AgentRunConfig(
            maxSteps = config.maxSteps,
            stuckThreshold = config.stuckThreshold,
            limitMode = config.executionLimitMode,
            maxDurationMs = config.maxDurationSec * 1_000L,
            riskGuardEnabled = config.riskGuardEnabled,
            scopeMode = config.scopeMode,
        ),
        frames = frames,
        observer = observer,
        decider = object : Decider {
            override fun decide(
                goal: String,
                frame: AgentFrame,
                observation: ObservationView,
                memory: List<String>,
                step: Int,
            ): Decision = vlmClient.decide(goal, frame, observation, memory, step, frame.seq, toolbox.enabledTools())
        },
        actuator = actuator,
        feedback = feedback,
        stop = stop,
        memory = { store.loadMemory().map { "${it.key}=${it.value}" } + extraContext() },
        onStepSnapshot = onStepSnapshot,
        toolbox = toolbox,
        runtimeLog = runtimeLog,
    )
}
