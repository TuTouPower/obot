package com.obot.app.voice

import android.content.Context
import android.util.Log
import com.obot.app.agent.RunResult
import com.obot.app.agent.VoiceSourceMode
import com.obot.app.bridge.BleGattTransport
import com.obot.app.bridge.BleVoiceGatt
import com.obot.app.bridge.HidMicState
import com.obot.app.bridge.PeripheralControlEvent
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 生产端侧语音运行时：托管离线 TTS、外设半双工静音/续听通道与 VoiceDialogCoordinator。
 */
internal class StandaloneVoiceRuntime(
    context: Context,
    private val transportProvider: () -> BleGattTransport?,
    private val runGoal: (String) -> RunResult,
    private val onHardStop: () -> Unit,
    private val onStatus: (String) -> Unit = {},
    ttsEngine: TtsEngine? = null,
    private val writeVoiceControl: (Byte) -> Boolean = { cmd ->
        val transport = transportProvider()
        if (transport == null || !transport.hasVoiceControl()) {
            cmd != BleVoiceGatt.CMD_LISTEN
        } else {
            transport.writeVoiceControl(cmd)
        }
    },
    private val asrEngine: OfflineAsrEngine = OfflineAsrEngine(ApkAsrAssetProvider(context.applicationContext)),
    tailGuardMs: Long = SpeechCoordinator.DEFAULT_TAIL_GUARD_MS,
    onFollowUpListeningChanged: (Boolean) -> Unit = {},
    onSpeakingChanged: (Boolean, String) -> Unit = { _, _ -> },
    phoneMic: PhoneMicCapture? = null,
    phoneMicPermission: PhoneMicPermission? = null,
    sourceMode: () -> VoiceSourceMode = { VoiceSourceMode.AUTO },
    peripheralMicState: () -> HidMicState = { HidMicState.UNKNOWN },
    peripheralConnected: () -> Boolean = { true },
    onTranscript: (String, Long) -> Unit = { _, _ -> },
    minimalModeProvider: () -> Boolean = { false },
) {
    private val bleControlExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "obot-voice-ble").apply { isDaemon = true }
    }

    private val ownedTts: OfflineTtsEngine? = if (ttsEngine == null) OfflineTtsEngine(context.applicationContext) else null
    private val engine: TtsEngine = ttsEngine ?: ownedTts!!

    val voiceControl: PeripheralVoiceControl = object : PeripheralVoiceControl {
        override fun setMuted(muted: Boolean): Boolean {
            val cmd = if (muted) BleVoiceGatt.CMD_MUTE else BleVoiceGatt.CMD_UNMUTE
            return submitVoiceControl(cmd)
        }

        override fun releaseMuteAsync() {
            if (bleControlExecutor.isShutdown) return
            runCatching {
                bleControlExecutor.execute {
                    runCatching { writeVoiceControl(BleVoiceGatt.CMD_UNMUTE) }
                        .onFailure { Log.w(TAG, "writeVoiceControl(unmute) failed: ${it.message}") }
                }
            }
        }

        override fun openFollowUpListen(): Boolean = submitVoiceControl(BleVoiceGatt.CMD_LISTEN)
    }

    private fun submitVoiceControl(cmd: Byte): Boolean = runCatching {
        // 与静音、解除静音、续听共用单线程队列，保证严格 FIFO 顺序且调用方收到写入确认
        bleControlExecutor.submit<Boolean> {
            writeVoiceControl(cmd)
        }.get(VOICE_CTRL_WAIT_MS, TimeUnit.MILLISECONDS)
    }.onFailure {
        Log.w(TAG, "writeVoiceControl($cmd) failed: ${it.message}")
    }.getOrDefault(false)

    val speech: SpeechCoordinator = SpeechCoordinator(
        engine = engine,
        mute = voiceControl,
        feedback = object : VoiceFeedback {
            override fun notify(message: String) = onStatus(message)
        },
        tailGuardMs = tailGuardMs,
        onSpeakingChanged = onSpeakingChanged,
    )

    val coordinator: VoiceDialogCoordinator = VoiceDialogCoordinator(
        speech = speech,
        voiceControl = voiceControl,
        transcribePcm = { pcm, asrStop -> asrEngine.transcribe(pcm, asrStop) },
        runGoal = runGoal,
        onHardStop = onHardStop,
        onStatus = onStatus,
        onFollowUpListeningChanged = onFollowUpListeningChanged,
        phoneMic = phoneMic,
        phoneMicPermission = phoneMicPermission,
        sourceMode = sourceMode,
        peripheralMicState = peripheralMicState,
        peripheralConnected = peripheralConnected,
        onTranscript = onTranscript,
        minimalModeProvider = minimalModeProvider,
    )

    fun onBleAudioPacket(raw: ByteArray) {
        if (BleVoiceGatt.parseAudioPacket(raw)?.flags == BleVoiceGatt.FLAG_START) {
            asrEngine.preloadAsync()
        }
        coordinator.onBleAudioPacket(raw)
    }

    fun onGoalFinished(goal: String, result: RunResult) = coordinator.onGoalFinished(goal, result)

    fun openManualVoiceListen(onCaptureStarted: ((Long) -> Unit)? = null): Boolean =
        coordinator.openManualVoiceListen(onCaptureStarted)

    fun onPeripheralEvent(event: PeripheralControlEvent) = coordinator.onPeripheralEvent(event)

    fun onPhonePermissionResult(granted: Boolean) = coordinator.onPhonePermissionResult(granted)

    /** 端侧任务运行态标记，供外设 BOOT 短按区分急停与开麦（尽力而为，不阻塞任务）。 */
    fun notifyTaskRunning(running: Boolean) {
        if (bleControlExecutor.isShutdown) return
        runCatching {
            bleControlExecutor.execute {
                runCatching {
                    writeVoiceControl(
                        if (running) BleVoiceGatt.CMD_TASK_START else BleVoiceGatt.CMD_TASK_IDLE,
                    )
                }
            }
        }
    }

    fun reopenFollowUpListen(accumulatedGoal: String, question: String, onCaptureStarted: ((Long) -> Unit)? = null): Boolean =
        coordinator.reopenFollowUpListen(accumulatedGoal, question, onCaptureStarted)

    /**
     * 把端侧收音源策略同步给固件：强制手机麦下发 `p`，自动/强制外设下发 `a`。
     * 连接建立、重连与设置变更时调用；断链由固件自行回落到自动跟随。
     */
    fun syncVoiceSourceMode(mode: VoiceSourceMode) {
        if (bleControlExecutor.isShutdown) return
        val cmd = if (mode == VoiceSourceMode.PHONE) {
            BleVoiceGatt.CMD_PHONE_MIC_FORCED
        } else {
            BleVoiceGatt.CMD_PHONE_MIC_AUTO
        }
        runCatching {
            bleControlExecutor.execute {
                runCatching { writeVoiceControl(cmd) }
                    .onFailure { Log.w(TAG, "writeVoiceControl(sourceMode=$mode) failed: ${it.message}") }
            }
        }
    }

    fun cancelAll() = coordinator.cancelAll()

    fun shutdown() {
        cancelAll()
        asrEngine.shutdown()
        bleControlExecutor.shutdown()
        ownedTts?.shutdown()
    }

    private companion object {
        const val TAG = "ObotVoiceRuntime"
        const val VOICE_CTRL_WAIT_MS = 3_000L
    }
}
