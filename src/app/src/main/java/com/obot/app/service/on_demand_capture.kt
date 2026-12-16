package com.obot.app.service

import com.obot.app.agent.AgentFrame
import com.obot.app.agent.FrameSource
import com.obot.app.agent.HardStopController
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** 单次按需无障碍截图结果，显式区分系统冷却限频与 FLAG_SECURE 防截屏窗口。 */
internal sealed class CaptureShotResult {
    data class Success(
        val jpegBase64: String,
        val digest: String,
        val capturedAtMs: Long,
        val width: Int = 1080,
        val height: Int = 2400,
        val contentSample: ByteArray? = null,
    ) : CaptureShotResult() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Success) return false
            return jpegBase64 == other.jpegBase64 &&
                digest == other.digest &&
                capturedAtMs == other.capturedAtMs &&
                width == other.width &&
                height == other.height &&
                contentSample.contentEquals(other.contentSample)
        }

        override fun hashCode(): Int {
            var result = jpegBase64.hashCode()
            result = 31 * result + digest.hashCode()
            result = 31 * result + capturedAtMs.hashCode()
            result = 31 * result + width
            result = 31 * result + height
            result = 31 * result + (contentSample?.contentHashCode() ?: 0)
            return result
        }
    }

    object RateLimited : CaptureShotResult()
    data class SecureBlocked(
        val windowToken: ObotAccessibilityService.SecureWindowToken? = null,
    ) : CaptureShotResult()
    data class Failed(val reason: String) : CaptureShotResult()
}

/**
 * 平时闭眼休眠、任务期按需取屏画面源：
 * - 空闲待命期绝不启动定时轮询，captureCount 保持 0；
 * - 仅在 latest() / waitNewerThan() 被任务步显式调用时触发单次无障碍截图；
 * - 内置 >=360ms 最小节拍（d005 实测魅族 20 冷却约 333ms）与限频码 3 有界退避重试；
 * - 急停或锁屏时立即返回 null，不产生额外截图。
 */
internal class OnDemandFrameSource(
    private val captureOneShot: () -> CaptureShotResult,
    private val canCapture: () -> Boolean,
    private val stop: HardStopController,
    private val clockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val rateLimitBackoffMs: Long = DEFAULT_RATE_LIMIT_BACKOFF_MS,
    private val maxRateLimitRetries: Int = DEFAULT_MAX_RATE_LIMIT_RETRIES,
    private val windowTokenProvider: (() -> Any?)? = null,
) : FrameSource {
    private val seqGenerator = AtomicLong(0L)
    private val captures = AtomicLong(0L)
    @Volatile
    private var lastShotMs: Long = -1L

    private data class FrameSecurityState(val windowToken: Any?)

    private val securityState = AtomicReference<FrameSecurityState?>(null)

    val lastFrameSecure: Boolean
        get() {
            val captured = securityState.get() ?: return false
            val provider = windowTokenProvider ?: return true
            val liveToken = provider()
            if (hasWindowTransitioned(captured.windowToken, liveToken)) {
                securityState.compareAndSet(captured, null)
                return false
            }
            return true
        }

    private fun hasWindowTransitioned(captured: Any?, live: Any?): Boolean {
        if (captured == null || live == null) return false
        if (captured is ObotAccessibilityService.SecureWindowToken && live is ObotAccessibilityService.SecureWindowToken) {
            return captured.hasTransitionedTo(live)
        }
        return captured != live
    }

    val captureCount: Long
        get() = captures.get()

    override fun latest(): AgentFrame? = captureWithPacing(timeoutMs = DEFAULT_SINGLE_SHOT_TIMEOUT_MS)

    override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame? {
        val frame = captureWithPacing(timeoutMs) ?: return null
        return if (frame.seq > seq) frame else null
    }

    private fun captureWithPacing(timeoutMs: Long): AgentFrame? {
        if (stop.isStopped() || !canCapture()) return null
        val deadline = clockMs() + timeoutMs.coerceAtLeast(minIntervalMs)
        waitMinimumInterval(deadline)
        if (stop.isStopped() || !canCapture()) return null

        var backoff = rateLimitBackoffMs
        for (attempt in 0..maxRateLimitRetries) {
            if (stop.isStopped() || !canCapture()) return null
            lastShotMs = clockMs()
            when (val result = captureOneShot()) {
                is CaptureShotResult.Success -> {
                    securityState.set(null)
                    captures.incrementAndGet()
                    val nextSeq = seqGenerator.incrementAndGet()
                    return AgentFrame(
                        seq = nextSeq,
                        jpegBase64 = result.jpegBase64,
                        digest = result.digest,
                        capturedAtMs = result.capturedAtMs,
                        width = result.width,
                        height = result.height,
                        contentSample = result.contentSample,
                    )
                }
                is CaptureShotResult.SecureBlocked -> {
                    val token = result.windowToken ?: windowTokenProvider?.invoke()
                    securityState.set(FrameSecurityState(token))
                    return null
                }
                CaptureShotResult.RateLimited -> {
                    if (attempt >= maxRateLimitRetries) return null
                    val remaining = deadline - clockMs()
                    if (remaining <= 0L) return null
                    sleepInterruptibly(minOf(backoff, remaining))
                    backoff = (backoff * 2).coerceAtMost(MAX_RATE_LIMIT_BACKOFF_MS)
                }
                is CaptureShotResult.Failed -> return null
            }
        }
        return null
    }

    private fun waitMinimumInterval(deadline: Long) {
        val previous = lastShotMs
        if (previous < 0L) return
        val elapsed = clockMs() - previous
        val needWait = minIntervalMs - elapsed
        if (needWait <= 0L) return
        val remaining = deadline - clockMs()
        if (remaining > 0L) {
            sleepInterruptibly(minOf(needWait, remaining))
        }
    }

    private fun sleepInterruptibly(ms: Long) {
        var remaining = ms.coerceAtLeast(0L)
        while (remaining > 0L && !stop.isStopped()) {
            val slice = minOf(remaining, SLEEP_SLICE_MS)
            sleeper(slice)
            remaining -= slice
        }
    }

    companion object {
        const val DEFAULT_MIN_INTERVAL_MS = 360L
        const val DEFAULT_RATE_LIMIT_BACKOFF_MS = 400L
        const val MAX_RATE_LIMIT_BACKOFF_MS = 1_100L
        const val DEFAULT_MAX_RATE_LIMIT_RETRIES = 2
        const val DEFAULT_SINGLE_SHOT_TIMEOUT_MS = 3_000L
        private const val SLEEP_SLICE_MS = 50L
    }
}
