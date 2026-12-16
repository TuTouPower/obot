package com.obot.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class VlmNonMultimodalAbortTest {
    @Test
    fun `upstream image rejection aborts the task immediately with a Chinese multimodal error`() {
        val feedback = mutableListOf<String>()
        var decisions = 0
        val frames = object : FrameSource {
            override fun latest(): AgentFrame = AgentFrame(1, "b64", "dig", 100L)
            override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame? = latest()
        }
        val observer = object : UiObserver {
            override fun snapshot(): UiSnapshot = UiSnapshot(foregroundPackage = "com.obot.testapp", allowedPackage = true)
            override fun elements(): List<String> = listOf("按钮")
        }
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 10, stuckThreshold = 3, frameTimeoutMs = 1_000L),
            frames = frames,
            observer = observer,
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ): Decision {
                    decisions++
                    return Decision(error = VlmClient.ERROR_NON_MULTIMODAL, frameSeq = frame.seq)
                }
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction): ExecutionResult = ExecutionResult(true)
                override fun releaseAll() = Unit
            },
            feedback = object : AgentFeedback {
                override fun notify(message: String) {
                    feedback += message
                }
            },
            stop = HardStopController(),
        )

        val result = runtime.run("点击按钮")
        assertEquals(1, decisions)
        assertTrue(feedback.last().contains("不支持图片输入"))
        assertTrue(feedback.last().contains("多模态"))
        assertTrue(result.blockedReason.contains("不支持图片输入"))
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_NON_MULTIMODAL, result.status)
    }
}
