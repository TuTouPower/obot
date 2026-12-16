package com.obot.app.voice

import com.obot.app.agent.HardStopController
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneMicCaptureTest {

    private class FakeInput(
        private val frames: List<Pair<Int, Long>>,
        private val stopAfterFrames: Boolean = false,
        private val throwOnRead: Boolean = false,
        private val stopController: HardStopController? = null,
    ) : PhoneAudioInput {
        var started = false
        var stopped = false
        var released = false
        private var index = 0
        var now = 0L

        override fun start(): Boolean {
            started = true
            return true
        }

        override fun read(buffer: ShortArray, count: Int): Int {
            if (throwOnRead) throw IllegalStateException("mic died")
            if (stopAfterFrames && stopController != null) stopController.trigger()
            val frame = frames.getOrNull(index) ?: return 0
            index++
            now += frame.second
            val amplitude = frame.first
            for (i in 0 until count) {
                buffer[i] = if (i % 2 == 0) amplitude.toShort() else (-amplitude).toShort()
            }
            return count
        }

        override fun stop() {
            stopped = true
        }

        override fun release() {
            released = true
        }
    }

    @Test
    fun `vad starts on speech, ends on silence and keeps pre-roll`() {
        val vad = PhoneMicVad(energyThreshold = 500, silenceMs = 300, maxUtteranceMs = 5_000)
        vad.reset(0)
        assertEquals(PhoneMicVadEvent.NONE, vad.feed(0, 100))
        assertEquals(PhoneMicVadEvent.SPEECH_START, vad.feed(900, 200))
        assertEquals(PhoneMicVadEvent.NONE, vad.feed(900, 300))
        assertEquals(PhoneMicVadEvent.NONE, vad.feed(0, 400))
        assertEquals(PhoneMicVadEvent.FINISH_SILENCE, vad.feed(0, 700))
        assertEquals("200ms pre-roll 应保留语音前静音，不裁剪", 0, vad.leadingSilenceSamples(16_000))

        val noPreRoll = PhoneMicVad(energyThreshold = 500, preRollMs = 0)
        noPreRoll.reset(0)
        assertEquals(PhoneMicVadEvent.SPEECH_START, noPreRoll.feed(900, 200))
        assertEquals(
            "无 pre-roll 时应裁剪 200ms 首部静音（3200 样本）",
            3_200,
            noPreRoll.leadingSilenceSamples(16_000),
        )
    }

    @Test
    fun `vad enforces max utterance and initial silence wait`() {
        val maxVad = PhoneMicVad(energyThreshold = 500, silenceMs = 300, maxUtteranceMs = 1_000)
        maxVad.reset(0)
        maxVad.feed(900, 10)
        assertEquals(PhoneMicVadEvent.FINISH_MAX_DURATION, maxVad.feed(900, 1_010))

        val idleVad = PhoneMicVad(energyThreshold = 500, initialWaitMs = 800)
        idleVad.reset(0)
        assertEquals(PhoneMicVadEvent.NONE, idleVad.feed(0, 700))
        assertEquals(PhoneMicVadEvent.FINISH_NO_SPEECH, idleVad.feed(0, 800))
    }

    @Test
    fun `capture returns pcm and always releases the recorder on silence end`() {
        val frames = buildList {
            repeat(5) { add(0 to 10L) }
            repeat(4) { add(900 to 10L) }
            repeat(40) { add(0 to 10L) }
        }
        val input = FakeInput(frames)
        val foreground = mutableListOf<Boolean>()
        val capture = AudioRecordPhoneMicCapture(
            vad = PhoneMicVad(energyThreshold = 500, silenceMs = 100, initialWaitMs = 2_000),
            clock = { input.now },
            inputFactory = { input },
            onCaptureActive = { foreground += it; true },
        )
        val result = capture.capture(HardStopController())
        assertTrue(result is PhoneMicResult.Success)
        assertTrue((result as PhoneMicResult.Success).pcm16le.size >= 3_200)
        assertEquals("采集前后必须切换 microphone 前台服务类型", listOf(true, false), foreground)
        assertTrue(input.started)
        assertTrue(input.stopped)
        assertTrue(input.released)
    }

    @Test
    fun `capture trims speech-deferred leading silence precisely and keeps little-endian samples`() {
        // 静音 1000ms 后才起音：默认 200ms 预卷应裁掉前 800ms，即 12960 个样本。
        val frames = buildList {
            repeat(100) { add(0 to 10L) }
            repeat(10) { add(1_000 to 10L) }
            repeat(40) { add(0 to 10L) }
        }
        val expected = ByteArray(frames.size * 160 * 2)
        var offset = 0
        for ((amplitude, _) in frames) {
            for (sample in 0 until 160) {
                val value = if (sample % 2 == 0) amplitude else -amplitude
                expected[offset++] = (value and 0xFF).toByte()
                expected[offset++] = ((value shr 8) and 0xFF).toByte()
            }
        }
        val input = FakeInput(frames)
        val vad = PhoneMicVad(
            energyThreshold = 500,
            silenceMs = 100,
            initialWaitMs = 2_000,
        )
        val result = AudioRecordPhoneMicCapture(
            vad = vad,
            clock = { input.now },
            inputFactory = { input },
        ).capture(HardStopController())
        assertTrue(result is PhoneMicResult.Success)
        assertEquals("起音后累计到 810ms 才进入预卷窗口", 12_960, vad.leadingSilenceSamples(16_000))
        val pcm = (result as PhoneMicResult.Success).pcm16le
        // 100 帧静音 + 10 帧语音 + 10 帧静音后触发静音断句，共消费 120 帧。
        val consumedBytes = 120 * 160 * 2
        assertEquals(consumedBytes - 12_960 * 2, pcm.size)
        assertArrayEquals(expected.copyOfRange(12_960 * 2, consumedBytes), pcm)
        assertEquals(
            "16-bit 小端：+1000 应为 E8 03，-1000 应为 18 FC",
            listOf(0xE8, 0x03, 0x18, 0xFC),
            pcm.copyOfRange(6_400, 6_404).map { it.toInt() and 0xFF },
        )
    }

    @Test
    fun `capture fails without speech and still releases the recorder`() {
        val input = FakeInput(List(300) { 0 to 10L })
        val capture = AudioRecordPhoneMicCapture(
            vad = PhoneMicVad(energyThreshold = 500, initialWaitMs = 100),
            clock = { input.now },
            inputFactory = { input },
        )
        val result = capture.capture(HardStopController())
        assertTrue(result is PhoneMicResult.Failure)
        assertTrue((result as PhoneMicResult.Failure).reason.contains("未检测到"))
        assertTrue(input.released)
    }

    @Test
    fun `capture releases recorder when read throws`() {
        val input = FakeInput(emptyList(), throwOnRead = true)
        val capture = AudioRecordPhoneMicCapture(
            vad = PhoneMicVad(),
            clock = { input.now },
            inputFactory = { input },
        )
        val result = capture.capture(HardStopController())
        assertTrue(result is PhoneMicResult.Failure)
        assertTrue(input.released)
    }

    @Test
    fun `capture aborts and releases recorder when hard stop triggers mid read`() {
        val stop = HardStopController()
        val input = FakeInput(List(50) { 900 to 10L }, stopAfterFrames = true, stopController = stop)
        val capture = AudioRecordPhoneMicCapture(
            vad = PhoneMicVad(energyThreshold = 500),
            clock = { input.now },
            inputFactory = { input },
        )
        val result = capture.capture(stop)
        assertTrue(result is PhoneMicResult.Failure)
        assertEquals("已停止", (result as PhoneMicResult.Failure).reason)
        assertTrue("急停必须调用 stop() 释放录音通道", input.stopped)
        assertTrue(input.released)
    }

    @Test
    fun `capture reports open failure without leaking a recorder`() {
        val capture = AudioRecordPhoneMicCapture(
            vad = PhoneMicVad(),
            clock = { 0L },
            inputFactory = { null },
        )
        val result = capture.capture(HardStopController())
        assertTrue(result is PhoneMicResult.Failure)
        assertFalse((result as PhoneMicResult.Failure).reason.isBlank())
    }

    @Test
    fun `capture fails explicitly before opening recorder when microphone foreground switch fails`() {
        val input = FakeInput(List(300) { 900 to 10L })
        val foreground = mutableListOf<Boolean>()
        val capture = AudioRecordPhoneMicCapture(
            vad = PhoneMicVad(energyThreshold = 500),
            clock = { input.now },
            inputFactory = { input },
            onCaptureActive = { foreground += it; false },
        )
        val result = capture.capture(HardStopController())
        assertTrue(result is PhoneMicResult.Failure)
        val reason = (result as PhoneMicResult.Failure).reason
        assertTrue("服务未就绪必须映射为中性明确文案而非静音: $reason", reason.contains("麦克风收音服务未就绪"))
        assertFalse("无障碍缺失不得误报为待命服务问题: $reason", reason.contains("待命"))
        assertTrue("前台服务未就绪时不得进入采集循环", !input.started)
        assertFalse("前台服务未就绪时不应先占用录音资源", input.released)
        assertEquals(listOf(true), foreground)
    }
}
