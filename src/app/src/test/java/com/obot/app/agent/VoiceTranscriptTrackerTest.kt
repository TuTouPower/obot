package com.obot.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTranscriptTrackerTest {
    @Test
    fun `immediate recognition keeps first result from its own turn`() {
        val tracker = VoiceTranscriptTracker { 1_000L }
        val outcome = tracker.awaitNext(2_000) { started ->
            started(4)
            tracker.record("其他轮次", 3)
            tracker.record("打开设置", 4)
            tracker.record("下一轮转录", 5)
            true
        }
        assertTrue(outcome is VoiceTranscriptOutcome.Captured)
        val record = (outcome as VoiceTranscriptOutcome.Captured).record
        assertEquals("打开设置", record.text)
        assertEquals(1_000L, record.atMs)
        assertEquals("下一轮转录", tracker.latest()?.text)
    }

    @Test
    fun `await next times out without fabricating a transcript`() {
        val tracker = VoiceTranscriptTracker()
        assertEquals(
            VoiceTranscriptOutcome.TimedOut,
            tracker.awaitNext(30) { started ->
                started(2)
                tracker.record("旧轮次", 1)
                true
            },
        )
        assertEquals("旧轮次", tracker.latest()?.text)
        val next = tracker.awaitNext(100) { started ->
            started(3)
            Thread { tracker.record("新轮次", 3) }.start()
            true
        }
        assertEquals("新轮次", (next as VoiceTranscriptOutcome.Captured).record.text)
    }

    @Test
    fun `concurrent waiter reports busy and failed start reports start failed`() {
        val tracker = VoiceTranscriptTracker()
        var nested: VoiceTranscriptOutcome? = null
        val outer = tracker.awaitNext(1_000) {
            // start 回调期间首个 waiter 仍占位：并发第二轮必须明确回 Busy 而非超时。
            nested = tracker.awaitNext(50) { true }
            false
        }
        assertEquals(VoiceTranscriptOutcome.Busy, nested)
        assertEquals(VoiceTranscriptOutcome.StartFailed, outer)

        // 启动失败后 waiter 必须释放，下一轮正常捕获。
        val recovered = tracker.awaitNext(100) { started ->
            started(9)
            tracker.record("恢复", 9)
            true
        }
        assertEquals("恢复", (recovered as VoiceTranscriptOutcome.Captured).record.text)
    }

    @Test
    fun `blank transcripts are ignored`() {
        val tracker = VoiceTranscriptTracker()
        tracker.record("   ", 1)
        assertNull(tracker.latest())
        tracker.record("有效", 2)
        assertTrue(tracker.latest()?.text == "有效")
    }
}
