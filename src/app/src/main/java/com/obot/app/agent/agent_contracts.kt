package com.obot.app.agent

import com.obot.app.input.TextInputReceipt

internal data class AgentFrame(
    val seq: Long,
    val jpegBase64: String,
    val digest: String,
    val capturedAtMs: Long,
    val width: Int = 1080,
    val height: Int = 2400,
    val contentSample: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AgentFrame) return false
        return seq == other.seq &&
            jpegBase64 == other.jpegBase64 &&
            digest == other.digest &&
            capturedAtMs == other.capturedAtMs &&
            width == other.width &&
            height == other.height &&
            contentSample.contentEquals(other.contentSample)
    }

    override fun hashCode(): Int {
        var result = seq.hashCode()
        result = 31 * result + jpegBase64.hashCode()
        result = 31 * result + digest.hashCode()
        result = 31 * result + capturedAtMs.hashCode()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + (contentSample?.contentHashCode() ?: 0)
        return result
    }
}

internal interface FrameSource {
    fun latest(): AgentFrame?
    fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame?
}

internal interface UiObserver {
    fun snapshot(): UiSnapshot
    fun elements(): List<String>
    fun contentSignature(): String? = null
    fun observeIndexed(): IndexedObservation? = null
}

internal interface Decider {
    fun decide(
        goal: String,
        frame: AgentFrame,
        observation: ObservationView,
        memory: List<String>,
        step: Int,
    ): Decision
}

internal data class ExecutionResult(
    val ok: Boolean,
    val reason: String = "",
    val textCommitted: Boolean = ok,
    val error: ActionError? = null,
    val textReceipt: TextInputReceipt? = null,
    /** 启动/深链动作回读到的实际前台包名；失败时也如实携带当前前台。 */
    val foregroundPackage: String = "",
)

internal interface Actuator {
    fun execute(action: AgentAction): ExecutionResult
    fun releaseAll()
}

internal enum class FeedbackCategory {
    STEP_PROGRESS,
    FINAL_RESULT,
    RISK_PAUSE,
    ASK_USER,
    ERROR,
}

internal interface AgentFeedback {
    fun notify(message: String)
    fun notify(message: String, category: FeedbackCategory) = notify(message)
}

internal interface HarnessToolbox {
    fun listApps(query: String): String = ""
    fun readScreen(): String = ""
    fun resolveElementCenter(target: String): Pair<Int, Int>? = null
    fun resolveTarget(target: String): TargetResolution? =
        resolveElementCenter(target)?.let { (x, y) ->
            TargetResolution.Matched(IndexedElement.synthetic(target, x, y), x, y, "legacy")
        }
    fun enabledTools(): Set<HarnessTool> = HarnessTool.DEFAULT_ALL
    fun remember(key: String, value: String): String = ""
    fun resolveForegroundAppLabel(packageName: String): String = packageName
    fun resolveLaunchPackage(target: String): String? = target
    fun currentTimeSummary(): String = ""
}

internal data class AgentRunConfig(
    val maxSteps: Int,
    val stuckThreshold: Int,
    val frameTimeoutMs: Long = 5_000L,
    val limitMode: ExecutionLimitMode = ExecutionLimitMode.STEPS,
    val maxDurationMs: Long = AgentConfig.DEFAULT_MAX_DURATION_SEC * 1_000L,
    val riskGuardEnabled: Boolean = true,
    val scopeMode: AgentScopeMode = AgentScopeMode.DAILY,
)

internal data class RunResult(
    val status: String,
    val stepsExecuted: Int = 0,
    val reply: String = "",
    val blockedReason: String = "",
    val actions: List<AgentAction> = emptyList(),
    val notes: List<String> = emptyList(),
    val noteProgress: String? = null,
    val finishStatus: FinishStatus? = null,
    val noteEntries: List<NotebookEntry> = emptyList(),
    val runtimeLogId: String? = null,
    val handoffKind: RiskHandoffKind? = null,
)
