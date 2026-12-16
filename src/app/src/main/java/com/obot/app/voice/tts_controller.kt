package com.obot.app.voice

import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

internal interface MuteControl {
    /** 同步确认外设静音或解除静音；返回 false 表示未能确认切换。 */
    fun setMuted(muted: Boolean): Boolean

    /** 急停/取消路径非阻塞排队解除静音，避免阻塞主线程与 HID 释放；默认委托同步释放。 */
    fun releaseMuteAsync() {
        setMuted(false)
    }
}

internal interface TtsEngine {
    fun speak(text: String, onDone: () -> Unit, onError: (String) -> Unit)
    fun stop()
    fun chineseOfflineAvailable(): Boolean
}

internal interface VoiceFeedback {
    fun notify(message: String)
}

internal class SpeechCoordinator(
    private val engine: TtsEngine,
    private val mute: MuteControl,
    private val feedback: VoiceFeedback,
    private val tailGuardMs: Long = 0L,
    private val scheduleAfter: (Long, () -> Unit) -> () -> Unit = ::defaultScheduleAfter,
    private val onSpeakingChanged: (Boolean, String) -> Unit = { _, _ -> },
) {
    private val lock = Any()
    private val muteLock = ReentrantLock()
    private var muted = false
    private var active = false
    private var unmutePending = false
    private var generation = 0L
    private var notifiedGen = 0L
    private var pendingTailCancel: (() -> Unit)? = null
    private var completionCallback: ((Boolean) -> Unit)? = null

    @Volatile
    internal var hostSpeakingObserver: ((Boolean, String) -> Unit)? = null

    fun isSpeaking(): Boolean = synchronized(lock) { active }

    private fun dispatchSpeakingChanged(speaking: Boolean, text: String) {
        runCatching { onSpeakingChanged(speaking, text) }
        runCatching { hostSpeakingObserver?.invoke(speaking, text) }
    }

    private fun clearStaleNotifiedStopIfIdle() {
        val notifyStop = synchronized(lock) {
            if (!active && notifiedGen != 0L) {
                notifiedGen = 0L
                true
            } else {
                false
            }
        }
        if (notifyStop) {
            dispatchSpeakingChanged(false, "")
        }
    }

    fun speak(text: String): Boolean = speak(text, null)

    fun speak(text: String, onFinished: ((Boolean) -> Unit)?): Boolean {
        // 非否定语境命中句概括跳过原文（t0111）：语音复读不得扩散屏幕诱导话术。
        val spokenText = com.obot.app.agent.ScreenTextFence.sanitizeForSpeech(text)
        if (text.isBlank()) {
            feedback.notify("识别结果为空，请重试")
            onFinished?.invoke(false)
            return false
        }
        if (!engine.chineseOfflineAvailable()) {
            feedback.notify("缺少离线中文语音包，请在系统设置中下载后重试")
            onFinished?.invoke(false)
            return false
        }
        val currentGen: Long
        var prevCallback: ((Boolean) -> Unit)? = null
        var needStopPrev = false
        synchronized(lock) {
            cancelTailLocked()
            if (active) {
                prevCallback = completionCallback
                completionCallback = null
                needStopPrev = true
            }
            // 先推进 generation，使 engine.stop() 触发的旧代际 onError 回调自动失效，避免误解静音与误报错
            generation += 1
            currentGen = generation
            active = true
            unmutePending = false
            completionCallback = onFinished
        }
        if (needStopPrev) {
            runCatching { engine.stop() }
        }
        prevCallback?.invoke(false)

        var failedCallback: ((Boolean) -> Unit)? = null
        var muteFailed = false
        var proceed = false
        muteLock.lock()
        try {
            val stillCurrentBefore = synchronized(lock) { active && generation == currentGen }
            if (!stillCurrentBefore) {
                releaseMuteIfIdleLocked(async = true)
            } else {
                var muteReady = muted
                if (!muteReady) {
                    val confirmed = runCatching { mute.setMuted(true) }.getOrDefault(false)
                    if (confirmed) {
                        muted = true
                        muteReady = true
                    }
                }
                val stillCurrentAfter = synchronized(lock) { active && generation == currentGen }
                when {
                    !stillCurrentAfter -> {
                        releaseMuteIfIdleLocked(async = true)
                    }
                    !muteReady -> {
                        muteFailed = true
                        synchronized(lock) {
                            if (active && generation == currentGen) {
                                active = false
                                failedCallback = completionCallback
                                completionCallback = null
                            }
                        }
                        releaseMuteIfIdleLocked(async = true)
                    }
                    else -> {
                        proceed = true
                    }
                }
            }
        } finally {
            muteLock.unlock()
        }
        drainPendingUnmute(async = true)

        if (muteFailed) {
            clearStaleNotifiedStopIfIdle()
            feedback.notify("外设静音确认失败，已取消播报")
            failedCallback?.invoke(false)
            return false
        }
        if (!proceed) {
            clearStaleNotifiedStopIfIdle()
            return false
        }

        val shouldNotifyStart = synchronized(lock) {
            if (active && generation == currentGen) {
                notifiedGen = currentGen
                true
            } else {
                false
            }
        }
        if (!shouldNotifyStart) {
            drainPendingUnmute(async = true)
            clearStaleNotifiedStopIfIdle()
            return false
        }
        dispatchSpeakingChanged(true, spokenText)

        try {
            engine.speak(
                spokenText,
                onDone = { onEngineDone(currentGen) },
                onError = { message ->
                    if (completeImmediately(currentGen, ok = false)) {
                        feedback.notify("播报失败：$message，请重试")
                    }
                },
            )
        } catch (e: Exception) {
            if (completeImmediately(currentGen, ok = false)) {
                feedback.notify("播报异常，请重试：${e.message.orEmpty()}")
            }
        }
        return true
    }

    fun cancel() {
        val callback: ((Boolean) -> Unit)?
        val shouldNotifyStop: Boolean
        synchronized(lock) {
            if (!active) return
            cancelTailLocked()
            shouldNotifyStop = (notifiedGen == generation)
            notifiedGen = 0L
            generation += 1
            active = false
            unmutePending = true
            callback = completionCallback
            completionCallback = null
        }
        try {
            runCatching { engine.stop() }
        } finally {
            drainPendingUnmute(async = true)
        }
        if (shouldNotifyStop) {
            dispatchSpeakingChanged(false, "")
        }
        callback?.invoke(false)
    }

    private fun onEngineDone(expectedGen: Long) {
        if (tailGuardMs <= 0L) {
            completeImmediately(expectedGen, ok = true)
            return
        }
        synchronized(lock) {
            if (!active || generation != expectedGen) return
            cancelTailLocked()
            pendingTailCancel = scheduleAfter(tailGuardMs) {
                completeImmediately(expectedGen, ok = true)
            }
        }
    }

    private fun completeImmediately(expectedGen: Long, ok: Boolean): Boolean {
        val callback: ((Boolean) -> Unit)?
        val shouldNotifyStop: Boolean
        synchronized(lock) {
            if (!active || generation != expectedGen) return false
            cancelTailLocked()
            shouldNotifyStop = (notifiedGen == expectedGen)
            notifiedGen = 0L
            active = false
            unmutePending = true
            callback = completionCallback
            completionCallback = null
        }
        muteLock.lock()
        try {
            releaseMuteIfIdleLocked(async = false)
        } finally {
            muteLock.unlock()
        }
        drainPendingUnmute(async = true)
        if (shouldNotifyStop) {
            dispatchSpeakingChanged(false, "")
        }
        callback?.invoke(ok)
        return true
    }

    private fun releaseMuteIfIdleLocked(async: Boolean) {
        val idle = synchronized(lock) {
            if (!active) {
                unmutePending = false
                true
            } else {
                false
            }
        }
        if (idle && muted) {
            muted = false
            if (async) {
                runCatching { mute.releaseMuteAsync() }
            } else {
                runCatching { mute.setMuted(false) }
            }
        }
    }

    private fun drainPendingUnmute(async: Boolean) {
        while (synchronized(lock) { unmutePending && !active }) {
            if (!muteLock.tryLock()) return
            try {
                releaseMuteIfIdleLocked(async)
            } finally {
                muteLock.unlock()
            }
        }
    }

    private fun cancelTailLocked() {
        pendingTailCancel?.invoke()
        pendingTailCancel = null
    }

    companion object {
        /** 魅族 20 实测 onDone 后音频排空 109–121ms + 室内余响，见 d006。 */
        const val DEFAULT_TAIL_GUARD_MS = 220L

        private val tailExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "obot-tts-tail").apply { isDaemon = true }
        }

        private fun defaultScheduleAfter(delayMs: Long, task: () -> Unit): () -> Unit {
            val future = tailExecutor.schedule(task, delayMs, TimeUnit.MILLISECONDS)
            return { future.cancel(false) }
        }
    }
}

internal object TtsLanguagePolicy {
    val preferredLocale: Locale = Locale.SIMPLIFIED_CHINESE

    fun isOfflineChineseVoice(voice: Voice): Boolean {
        val locale = voice.locale ?: return false
        if (!locale.language.equals(preferredLocale.language, ignoreCase = true)) return false
        if (voice.isNetworkConnectionRequired) return false
        val features = voice.features.orEmpty()
        if (TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED in features) return false
        return true
    }

    fun selectOfflineChineseVoice(voices: Collection<Voice>?): Voice? {
        if (voices.isNullOrEmpty()) return null
        return voices
            .filter(::isOfflineChineseVoice)
            .sortedWith(
                compareByDescending<Voice> {
                    it.locale.country.equals(preferredLocale.country, ignoreCase = true)
                }
                    .thenByDescending { it.quality }
                    .thenBy { it.latency }
                    .thenBy { it.name }
            )
            .firstOrNull()
    }

    fun unavailableMessage(locale: Locale = preferredLocale): String =
        "系统缺少${locale.displayLanguage}离线语音包，请在系统设置中下载"
}
