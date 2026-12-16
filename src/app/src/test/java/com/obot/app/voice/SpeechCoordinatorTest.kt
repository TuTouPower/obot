package com.obot.app.voice

import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class SpeechCoordinatorTest {
    @Test
    fun `mute is applied before speech and released on completion`() {
        val engine = FakeTtsEngine()
        val mute = FakeMute()
        val coordinator = SpeechCoordinator(engine, mute, FakeFeedback())
        assertTrue(coordinator.speak("你好"))
        assertEquals(listOf("你好"), engine.spoken)
        engine.complete()
        assertEquals(listOf(true, false), mute.states)
    }

    @Test
    fun `error, cancel and exception all release mute exactly once`() {
        val engine = FakeTtsEngine()
        val mute = FakeMute()
        val coordinator = SpeechCoordinator(engine, mute, FakeFeedback())
        coordinator.speak("一")
        engine.fail("引擎错误")
        assertEquals(listOf(true, false), mute.states)

        coordinator.speak("二")
        coordinator.cancel()
        assertEquals(listOf(true, false, true, false), mute.states)

        engine.throwOnSpeak = true
        coordinator.speak("三")
        assertEquals(listOf(true, false, true, false, true, false), mute.states)
    }

    @Test
    fun `missing offline chinese voice skips mute and notifies user`() {
        val engine = FakeTtsEngine().apply { chineseAvailable = false }
        val mute = FakeMute()
        val feedback = FakeFeedback()
        val coordinator = SpeechCoordinator(engine, mute, feedback)
        assertFalse(coordinator.speak("你好"))
        assertTrue(mute.states.isEmpty())
        assertTrue(feedback.messages.any { it.contains("离线中文语音包") })
    }

    @Test
    fun `blank text is rejected without touching mute`() {
        val engine = FakeTtsEngine()
        val mute = FakeMute()
        val feedback = FakeFeedback()
        assertFalse(SpeechCoordinator(engine, mute, feedback).speak("  "))
        assertTrue(mute.states.isEmpty())
        assertTrue(feedback.messages.isNotEmpty())
    }

    @Test
    fun `speech aborts without speaking when peripheral mute confirmation fails`() {
        val engine = FakeTtsEngine()
        val mute = FakeMute().apply { confirmMute = false }
        val feedback = FakeFeedback()
        var finishedResult: Boolean? = null
        val coordinator = SpeechCoordinator(engine, mute, feedback)

        assertFalse(coordinator.speak("你好") { finishedResult = it })
        assertEquals(listOf(true), mute.states)
        assertTrue(engine.spoken.isEmpty())
        assertEquals(false, finishedResult)
        assertTrue(feedback.messages.any { it.contains("静音") })
    }

    @Test
    fun `offline chinese voice selection excludes network and uninstalled voices`() {
        val networkZh = Voice("zh-net", Locale.SIMPLIFIED_CHINESE, Voice.QUALITY_VERY_HIGH, Voice.LATENCY_NORMAL, true, emptySet())
        val uninstalledZh = Voice(
            "zh-missing",
            Locale.SIMPLIFIED_CHINESE,
            Voice.QUALITY_HIGH,
            Voice.LATENCY_NORMAL,
            false,
            setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED),
        )
        val offlineEn = Voice("en-local", Locale.US, Voice.QUALITY_HIGH, Voice.LATENCY_LOW, false, emptySet())
        val offlineTw = Voice("zh-tw-local", Locale.TRADITIONAL_CHINESE, Voice.QUALITY_HIGH, Voice.LATENCY_NORMAL, false, emptySet())
        val offlineCn = Voice("zh-cn-local", Locale.SIMPLIFIED_CHINESE, Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, false, emptySet())

        assertNull(TtsLanguagePolicy.selectOfflineChineseVoice(listOf(networkZh, uninstalledZh, offlineEn)))
        assertEquals(
            offlineCn,
            TtsLanguagePolicy.selectOfflineChineseVoice(listOf(networkZh, uninstalledZh, offlineEn, offlineTw, offlineCn)),
        )
        assertEquals(
            offlineTw,
            TtsLanguagePolicy.selectOfflineChineseVoice(listOf(networkZh, offlineTw)),
        )
    }

    @Test
    fun `cancel during blocked mute confirmation returns without blocking and releases orphan mute`() {
        val engine = FakeTtsEngine()
        val muteEntered = java.util.concurrent.CountDownLatch(1)
        val allowMuteReturn = java.util.concurrent.CountDownLatch(1)
        val unmuted = java.util.concurrent.CountDownLatch(1)
        val states = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val blockingMute = object : MuteControl {
            override fun setMuted(muted: Boolean): Boolean {
                states += muted
                if (muted) {
                    muteEntered.countDown()
                    allowMuteReturn.await(2, java.util.concurrent.TimeUnit.SECONDS)
                } else {
                    unmuted.countDown()
                }
                return true
            }
        }
        val coordinator = SpeechCoordinator(engine, blockingMute, FakeFeedback())
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val speakFuture = pool.submit<Boolean> { coordinator.speak("测试打断") }
            assertTrue(muteEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))

            val t0 = System.nanoTime()
            coordinator.cancel()
            val cancelMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertTrue("cancel() 必须非阻塞返回，耗时=${cancelMs}ms", cancelMs < 200L)

            allowMuteReturn.countDown()
            assertFalse(speakFuture.get(2, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("取消发生在静音确认中途时，确认返回后必须释放孤儿静音", unmuted.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("已取消的播报不得启动 TTS", engine.spoken.isEmpty())
            assertEquals(listOf(true, false), states.toList())
        } finally {
            allowMuteReturn.countDown()
            pool.shutdownNow()
        }
    }

    private class FakeTtsEngine : TtsEngine {
        var chineseAvailable = true
        var throwOnSpeak = false
        val spoken = mutableListOf<String>()
        private var done: (() -> Unit)? = null
        private var error: ((String) -> Unit)? = null

        override fun speak(text: String, onDone: () -> Unit, onError: (String) -> Unit) {
            if (throwOnSpeak) throw IllegalStateException("boom")
            spoken += text
            done = onDone
            error = onError
        }

        override fun stop() = Unit

        override fun chineseOfflineAvailable(): Boolean = chineseAvailable

        fun complete() = done?.invoke()
        fun fail(message: String) = error?.invoke(message)
    }

    private class FakeMute : MuteControl {
        var confirmMute = true
        val states = mutableListOf<Boolean>()
        override fun setMuted(muted: Boolean): Boolean {
            states += muted
            return if (muted) confirmMute else true
        }
    }

    private class FakeFeedback : VoiceFeedback {
        val messages = mutableListOf<String>()
        override fun notify(message: String) {
            messages += message
        }
    }
}
