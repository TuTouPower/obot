package com.obot.app.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import com.obot.app.agent.HardStopController
import java.io.ByteArrayOutputStream

private const val PHONE_MIC_FRAME_SAMPLES = 160
private const val TAG = "ObotPhoneMic"

/** 手机麦克风短时收音结果；失败时带可诊断中文原因。 */
internal sealed interface PhoneMicResult {
    data class Success(val pcm16le: ByteArray) : PhoneMicResult
    data class Failure(val reason: String) : PhoneMicResult
}

/** 按需懒申请录音权限的门闩；request 返回是否已发起系统运行时权限请求。 */
internal interface PhoneMicPermission {
    fun isGranted(): Boolean
    fun request(): Boolean
}

/** 一次短时手机麦克风采集；实现必须在 finally 中 stop+release。 */
internal interface PhoneMicCapture {
    fun capture(stop: HardStopController): PhoneMicResult
}

internal enum class PhoneMicVadEvent {
    NONE,
    SPEECH_START,
    FINISH_SILENCE,
    FINISH_MAX_DURATION,
    FINISH_NO_SPEECH,
}

/**
 * 手机麦端侧能量 VAD：静音断句、首句等待超时与最大单句时长保护。
 * 纯 JVM 可测，不接触 AudioRecord。
 */
internal class PhoneMicVad(
    private val energyThreshold: Int = DEFAULT_ENERGY_THRESHOLD,
    private val silenceMs: Long = DEFAULT_SILENCE_MS,
    private val maxUtteranceMs: Long = DEFAULT_MAX_UTTERANCE_MS,
    private val initialWaitMs: Long = DEFAULT_INITIAL_WAIT_MS,
    private val preRollMs: Long = DEFAULT_PRE_ROLL_MS,
) {
    private var startedAtMs = 0L
    private var speechStartedAtMs = 0L
    private var lastLoudAtMs = 0L
    private var speechStarted = false

    fun reset(nowMs: Long) {
        startedAtMs = nowMs
        speechStartedAtMs = 0L
        lastLoudAtMs = 0L
        speechStarted = false
    }

    fun feed(rms: Int, nowMs: Long): PhoneMicVadEvent {
        val wasStarted = speechStarted
        if (rms >= energyThreshold) {
            if (!speechStarted) {
                speechStarted = true
                speechStartedAtMs = nowMs
            }
            lastLoudAtMs = nowMs
        }
        if (!wasStarted && speechStarted) {
            return PhoneMicVadEvent.SPEECH_START
        }
        if (speechStarted) {
            if (nowMs - speechStartedAtMs >= maxUtteranceMs) {
                return PhoneMicVadEvent.FINISH_MAX_DURATION
            }
            if (lastLoudAtMs > 0 && nowMs - lastLoudAtMs >= silenceMs) {
                return PhoneMicVadEvent.FINISH_SILENCE
            }
            return PhoneMicVadEvent.NONE
        }
        if (nowMs - startedAtMs >= initialWaitMs) {
            return PhoneMicVadEvent.FINISH_NO_SPEECH
        }
        return PhoneMicVadEvent.NONE
    }

    /** 需要丢弃的起始静音样本数，保留一小段预卷避免吞掉首字。 */
    fun leadingSilenceSamples(sampleRate: Int): Int {
        if (!speechStarted || speechStartedAtMs <= startedAtMs) return 0
        val keepFromMs = (speechStartedAtMs - preRollMs).coerceAtLeast(startedAtMs)
        return ((keepFromMs - startedAtMs) * sampleRate / 1000L).toInt()
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val DEFAULT_ENERGY_THRESHOLD = 600
        const val DEFAULT_SILENCE_MS = 900L
        const val DEFAULT_MAX_UTTERANCE_MS = 10_000L
        const val DEFAULT_INITIAL_WAIT_MS = 3_000L
        const val DEFAULT_PRE_ROLL_MS = 200L

        fun rms(samples: ShortArray, count: Int): Int {
            if (count <= 0) return 0
            var sum = 0.0
            for (i in 0 until count) {
                val value = samples[i].toDouble()
                sum += value * value
            }
            return kotlin.math.sqrt(sum / count).toInt()
        }
    }
}

/** 可注入的录音输入源，便于 JVM 单测验证读取/停止/释放路径。 */
internal interface PhoneAudioInput {
    fun start(): Boolean
    fun read(buffer: ShortArray, count: Int): Int
    fun stop()
    fun release()
}

internal fun interface PhoneAudioInputFactory {
    fun open(): PhoneAudioInput?
}

/** 真实 AudioRecord 封装；构造失败返回 null。 */
internal class AudioRecordPhoneAudioInput private constructor(
    private val record: AudioRecord,
) : PhoneAudioInput {
    override fun start(): Boolean = runCatching { record.startRecording() }
        .map { record.recordingState == AudioRecord.RECORDSTATE_RECORDING }
        .getOrDefault(false)

    override fun read(buffer: ShortArray, count: Int): Int =
        record.read(buffer, 0, count, AudioRecord.READ_BLOCKING)

    override fun stop() {
        runCatching { record.stop() }
    }

    override fun release() {
        runCatching { record.release() }
    }

    companion object {
        @SuppressLint("MissingPermission")
        fun openDefault(): PhoneAudioInput? {
            val minBuffer = AudioRecord.getMinBufferSize(
                PhoneMicVad.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuffer <= 0) return null
            val record = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    PhoneMicVad.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuffer, PHONE_MIC_FRAME_SAMPLES * 2 * 4),
                )
            }.getOrNull() ?: return null
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { record.release() }
                return null
            }
            return AudioRecordPhoneAudioInput(record)
        }
    }
}

/**
 * AudioRecord 16kHz/16-bit/单声道短时采集：
 * - 静音断句、首句等待超时、最大单句时长三重结束条件；
 * - HardStopController 可即时打断阻塞 read；
 * - 采集前后分别切换 microphone 前台服务类型，确保待命态后台可录；
 * - 任何异常/急停路径都在 finally 中 stop + release 归还系统麦克风。
 */
internal class AudioRecordPhoneMicCapture(
    private val vad: PhoneMicVad = PhoneMicVad(),
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val inputFactory: PhoneAudioInputFactory = PhoneAudioInputFactory { AudioRecordPhoneAudioInput.openDefault() },
    private val onCaptureActive: (Boolean) -> Boolean = { true },
) : PhoneMicCapture {

    override fun capture(stop: HardStopController): PhoneMicResult {
        // 先升级 microphone 前台服务类型，再创建 AudioRecord，避免在后台权限尚未就绪时占用录音资源。
        val foregroundReady = try {
            onCaptureActive(true)
        } catch (error: Exception) {
            Log.w(TAG, "onCaptureActive(true) failed: ${error.javaClass.simpleName}: ${error.message}")
            false
        }
        if (!foregroundReady) {
            return PhoneMicResult.Failure("麦克风收音服务未就绪，无法开始收音；请检查无障碍服务状态后重试")
        }
        fun downgrade() {
            runCatching { onCaptureActive(false) }
        }
        val record = try {
            inputFactory.open()
        } catch (error: SecurityException) {
            downgrade()
            return PhoneMicResult.Failure("缺少麦克风录音权限")
        } catch (error: Exception) {
            downgrade()
            return PhoneMicResult.Failure("打开手机麦克风失败：${error.message ?: error.javaClass.simpleName}")
        } ?: run {
            downgrade()
            return PhoneMicResult.Failure("手机麦克风不可用（初始化失败或缺少权限）")
        }
        val pcm = ByteArrayOutputStream(PHONE_MIC_FRAME_SAMPLES * 2 * 32)
        val frame = ShortArray(PHONE_MIC_FRAME_SAMPLES)
        var speechDetected = false
        try {
            if (!record.start()) return PhoneMicResult.Failure("手机麦克风无法开始录音")
            vad.reset(clock())
            while (!stop.isStopped()) {
                val read = record.read(frame, frame.size)
                if (read <= 0) {
                    if (stop.isStopped()) break
                    return PhoneMicResult.Failure("手机麦克风读取失败（$read）")
                }
                val event = vad.feed(PhoneMicVad.rms(frame, read), clock())
                if (event == PhoneMicVadEvent.SPEECH_START) speechDetected = true
                appendPcm(pcm, frame, read)
                if (event != PhoneMicVadEvent.NONE && event != PhoneMicVadEvent.SPEECH_START) {
                    break
                }
            }
        } catch (error: SecurityException) {
            return PhoneMicResult.Failure("缺少麦克风录音权限")
        } catch (error: Exception) {
            return PhoneMicResult.Failure("手机麦克风采集失败：${error.message ?: error.javaClass.simpleName}")
        } finally {
            runCatching { record.stop() }
            runCatching { record.release() }
            try {
                onCaptureActive(false)
            } catch (error: Exception) {
                Log.w(TAG, "onCaptureActive(false) failed: ${error.javaClass.simpleName}: ${error.message}")
            }
        }
        if (stop.isStopped()) return PhoneMicResult.Failure("已停止")
        val captured = pcm.toByteArray()
        if (!speechDetected || captured.size < MIN_PCM_BYTES) {
            return PhoneMicResult.Failure("未检测到手机麦克风有效声音")
        }
        return PhoneMicResult.Success(trimLeadingSilence(captured))
    }

    private fun trimLeadingSilence(pcm: ByteArray): ByteArray {
        val dropSamples = vad.leadingSilenceSamples(PhoneMicVad.SAMPLE_RATE)
        val dropBytes = (dropSamples * 2).coerceAtMost(pcm.size)
        if (dropBytes <= 0 || dropBytes >= pcm.size) return pcm
        return pcm.copyOfRange(dropBytes, pcm.size)
    }

    private fun appendPcm(out: ByteArrayOutputStream, frame: ShortArray, count: Int) {
        for (i in 0 until count) {
            val value = frame[i].toInt()
            out.write(value and 0xFF)
            out.write((value shr 8) and 0xFF)
        }
    }

    companion object {
        private const val MIN_PCM_BYTES = 3_200
    }
}
