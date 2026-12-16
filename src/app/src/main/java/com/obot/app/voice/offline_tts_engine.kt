package com.obot.app.voice

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal class OfflineTtsEngine(
    context: Context,
    private val onInitChanged: (() -> Unit)? = null,
) : TtsEngine {
    private val initialized = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val callbacks = ConcurrentHashMap<String, Pair<() -> Unit, (String) -> Unit>>()
    private val tts: TextToSpeech

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (released.get()) return@TextToSpeech
            initialized.set(status == TextToSpeech.SUCCESS)
            onInitChanged?.invoke()
        }
        tts.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                utteranceId?.let { callbacks.remove(it)?.first?.invoke() }
            }

            @Deprecated("Deprecated in Android API 21")
            override fun onError(utteranceId: String?) {
                utteranceId?.let { callbacks.remove(it)?.second?.invoke("播报出错") }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                utteranceId?.let { callbacks.remove(it)?.second?.invoke("播报错误码 $errorCode") }
            }
        })
    }

    override fun speak(text: String, onDone: () -> Unit, onError: (String) -> Unit) {
        if (!initialized.get()) {
            onError("TTS 未就绪")
            return
        }
        val offlineVoice = selectOfflineVoice()
        if (offlineVoice == null) {
            onError(TtsLanguagePolicy.unavailableMessage())
            return
        }
        if (tts.setVoice(offlineVoice) != TextToSpeech.SUCCESS) {
            onError(TtsLanguagePolicy.unavailableMessage())
            return
        }
        val utteranceId = "obot_${System.nanoTime()}"
        callbacks[utteranceId] = onDone to onError
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
        }
        if (tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId) != TextToSpeech.SUCCESS) {
            callbacks.remove(utteranceId)
            onError("播报启动失败")
        }
    }

    override fun stop() {
        tts.stop()
        val pending = callbacks.values.toList()
        callbacks.clear()
        pending.forEach { it.second("播报已取消") }
    }

    fun isReady(): Boolean = initialized.get()

    override fun chineseOfflineAvailable(): Boolean =
        initialized.get() && selectOfflineVoice() != null

    private fun selectOfflineVoice(): Voice? =
        TtsLanguagePolicy.selectOfflineChineseVoice(runCatching { tts.voices }.getOrNull())

    internal fun shutdown() {
        released.set(true)
        initialized.set(false)
        val pending = callbacks.values.toList()
        callbacks.clear()
        pending.forEach { it.second("播报已释放") }
        tts.setOnUtteranceProgressListener(null)
        tts.shutdown()
    }
}
