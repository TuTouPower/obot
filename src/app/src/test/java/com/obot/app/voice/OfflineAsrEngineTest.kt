package com.obot.app.voice

import com.obot.app.agent.HardStopController
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class OfflineAsrEngineTest {

    private val assets = AsrModelAssets(File("/tmp/model.int8.onnx"), File("/tmp/tokens.txt"))

    private class FakeAssetProvider(
        private val assets: AsrModelAssets,
        private val failure: AsrAssetException? = null,
        val calls: AtomicInteger = AtomicInteger(),
    ) : AsrAssetProvider {
        override fun ensureReady(): AsrModelAssets {
            calls.incrementAndGet()
            failure?.let { throw it }
            return assets
        }

        override fun status(): AsrAssetStatus = AsrAssetStatus(failure == null)
    }

    private class FakeFactory(
        private val result: String = "打开设置",
        val creates: AtomicInteger = AtomicInteger(),
        val releases: AtomicInteger = AtomicInteger(),
        val recognizeEntered: CountDownLatch = CountDownLatch(1),
        val releaseGate: CountDownLatch? = null,
    ) : OfflineRecognizerFactory {
        override fun create(assets: AsrModelAssets): OfflineRecognizerHandle {
            creates.incrementAndGet()
            return object : OfflineRecognizerHandle {
                override fun recognize(samples: FloatArray): String {
                    recognizeEntered.countDown()
                    releaseGate?.await(2, TimeUnit.SECONDS)
                    return result
                }

                override fun release() {
                    releases.incrementAndGet()
                }
            }
        }
    }

    @Test
    fun `pcm16le conversion preserves signed samples`() {
        val pcm = byteArrayOf(
            0x00, 0x00,
            0xFF.toByte(), 0x7F,
            0x00, 0x80.toByte(),
            0x01, 0x00,
        )
        val samples = OfflineAsrEngine.pcm16leToFloat(pcm)
        assertEquals(4, samples.size)
        assertEquals(0f, samples[0], 0.0001f)
        assertTrue(samples[1] > 0.999f)
        assertEquals(-1f, samples[2], 0.0001f)
        assertTrue(samples[3] > 0f)
    }

    @Test
    fun `lazy preheat loads once and transcribe reuses the recognizer`() {
        val provider = FakeAssetProvider(assets)
        val factory = FakeFactory()
        val engine = newEngine(provider, factory)
        try {
            assertFalse(engine.isLoaded())
            engine.preloadAsync()
            assertTrue(waitUntil { engine.isLoaded() })
            assertEquals(1, factory.creates.get())
            val result = engine.transcribe(byteArrayOf(0, 0, 1, 0))
            assertTrue(result is AsrResult.Success)
            assertEquals("打开设置", (result as AsrResult.Success).text)
            assertEquals(1, factory.creates.get())
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun `empty audio and asset failures return structured diagnostics`() {
        val missing = newEngine(
            FakeAssetProvider(assets, AsrAssetException(AsrError.MISSING_ASSETS, "模型缺失")),
            FakeFactory(),
        )
        try {
            val result = missing.transcribe(byteArrayOf(0, 0))
            assertTrue(result is AsrResult.Failure)
            assertEquals(AsrError.MISSING_ASSETS, (result as AsrResult.Failure).error)
        } finally {
            missing.shutdown()
        }

        val empty = newEngine(FakeAssetProvider(assets), FakeFactory())
        try {
            val result = empty.transcribe(ByteArray(0))
            assertTrue(result is AsrResult.Failure)
            assertEquals(AsrError.EMPTY_AUDIO, (result as AsrResult.Failure).error)
        } finally {
            empty.shutdown()
        }
    }

    @Test
    fun `hard stop before recognition returns cancelled and never creates a stream`() {
        val factory = FakeFactory()
        val engine = newEngine(FakeAssetProvider(assets), factory)
        val stop = HardStopController()
        stop.trigger()
        try {
            val result = engine.transcribe(byteArrayOf(0, 0, 1, 0), stop)
            assertTrue(result is AsrResult.Failure)
            assertEquals(AsrError.CANCELLED, (result as AsrResult.Failure).error)
            assertEquals(0, factory.creates.get())
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun `idle release drops native handle and next transcribe reloads`() {
        var now = 0L
        val factory = FakeFactory()
        val engine = OfflineAsrEngine(
            assetProvider = FakeAssetProvider(assets),
            factory = factory,
            idleReleaseMs = 20L,
            clock = { now },
            preloadExecutor = Executors.newSingleThreadExecutor(),
            releaseScheduler = Executors.newSingleThreadScheduledExecutor(),
        )
        try {
            val first = engine.transcribe(byteArrayOf(0, 0, 1, 0))
            assertTrue("第一次识别应成功: $first", first is AsrResult.Success)
            assertEquals(1, factory.creates.get())
            now = 100L
            assertTrue(waitUntil { !engine.isLoaded() })
            assertTrue(engine.transcribe(byteArrayOf(0, 0, 1, 0)) is AsrResult.Success)
            assertEquals(2, factory.creates.get())
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun `preheat without transcribe releases after idle`() {
        var now = 0L
        val factory = FakeFactory()
        val engine = OfflineAsrEngine(
            assetProvider = FakeAssetProvider(assets),
            factory = factory,
            idleReleaseMs = 20L,
            clock = { now },
            preloadExecutor = Executors.newSingleThreadExecutor(),
            releaseScheduler = Executors.newSingleThreadScheduledExecutor(),
        )
        try {
            engine.preloadAsync()
            assertTrue(waitUntil { engine.isLoaded() })
            now = 100L
            assertTrue(waitUntil { !engine.isLoaded() })
            assertEquals(1, factory.releases.get())
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun `hard stop during preheat cancels without waiting full preload window`() {
        val gate = CountDownLatch(1)
        val factory = object : OfflineRecognizerFactory {
            override fun create(assets: AsrModelAssets): OfflineRecognizerHandle {
                gate.await(2, TimeUnit.SECONDS)
                return object : OfflineRecognizerHandle {
                    override fun recognize(samples: FloatArray): String = "不应执行"
                    override fun release() = Unit
                }
            }
        }
        val engine = OfflineAsrEngine(
            assetProvider = FakeAssetProvider(assets),
            factory = factory,
            idleReleaseMs = 0L,
            clock = { 0L },
            preloadExecutor = Executors.newSingleThreadExecutor(),
            releaseScheduler = Executors.newSingleThreadScheduledExecutor(),
        )
        val stop = HardStopController()
        val caller = Executors.newSingleThreadExecutor()
        val startedAt = System.currentTimeMillis()
        try {
            engine.preloadAsync()
            val pending = caller.submit<AsrResult> {
                engine.transcribe(byteArrayOf(0, 0, 1, 0), stop)
            }
            // 先让 transcribe 真正进入 awaitPreload 轮询，再触发硬急停；
            // 旧实现会在 30 秒阻塞等待，无法在 1.5 秒内返回。
            Thread.sleep(100)
            stop.trigger()
            val result = pending.get(2, TimeUnit.SECONDS)
            assertTrue(result is AsrResult.Failure)
            assertEquals(AsrError.CANCELLED, (result as AsrResult.Failure).error)
            assertTrue("硬急停不应等待完整预热窗", System.currentTimeMillis() - startedAt < 1_500L)
        } finally {
            gate.countDown()
            caller.shutdownNow()
            engine.shutdown()
        }
    }

    @Test
    fun `repeated preload requests reuse one recognizer`() {
        val factory = FakeFactory()
        val engine = newEngine(FakeAssetProvider(assets), factory)
        try {
            engine.preloadAsync()
            engine.preloadAsync()
            assertTrue(waitUntil { engine.isLoaded() })
            assertEquals(1, factory.creates.get())
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun `asset checksum load failure and empty text are distinguishable`() {
        val checksum = newEngine(
            FakeAssetProvider(assets, AsrAssetException(AsrError.ASSET_CHECKSUM, "校验失败")),
            FakeFactory(),
        )
        try {
            val result = checksum.transcribe(byteArrayOf(0, 0, 1, 0))
            assertEquals(AsrError.ASSET_CHECKSUM, (result as AsrResult.Failure).error)
        } finally {
            checksum.shutdown()
        }

        val loadFailure = newEngine(
            FakeAssetProvider(assets),
            OfflineRecognizerFactory { throw RuntimeException("native init failed") },
        )
        try {
            val result = loadFailure.transcribe(byteArrayOf(0, 0, 1, 0))
            assertEquals(AsrError.LOAD_FAILED, (result as AsrResult.Failure).error)
        } finally {
            loadFailure.shutdown()
        }

        val emptyText = newEngine(FakeAssetProvider(assets), FakeFactory(result = ""))
        try {
            val result = emptyText.transcribe(byteArrayOf(0, 0, 1, 0))
            assertEquals(AsrError.EMPTY_TEXT, (result as AsrResult.Failure).error)
        } finally {
            emptyText.shutdown()
        }
    }

    @Test
    fun `shutdown during preload releases the created handle`() {
        val createEntered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        var releases = 0
        val factory = OfflineRecognizerFactory {
            createEntered.countDown()
            while (gate.count > 0) {
                try {
                    gate.await()
                } catch (_: InterruptedException) {
                    // shutdownNow 会中断预热线程；这里模拟原生 create 不可中断，继续等待显式放行。
                }
            }
            object : OfflineRecognizerHandle {
                override fun recognize(samples: FloatArray): String = "不应执行"
                override fun release() {
                    releases += 1
                }
            }
        }
        val engine = OfflineAsrEngine(
            assetProvider = FakeAssetProvider(assets),
            factory = factory,
            idleReleaseMs = 0L,
            clock = { 0L },
            preloadExecutor = Executors.newSingleThreadExecutor(),
            releaseScheduler = Executors.newSingleThreadScheduledExecutor(),
        )
        try {
            engine.preloadAsync()
            assertTrue(createEntered.await(2, TimeUnit.SECONDS))
            engine.shutdown()
            gate.countDown()
            assertTrue(waitUntil { releases == 1 })
            assertFalse(engine.isLoaded())
        } finally {
            gate.countDown()
            engine.shutdown()
        }
    }

    private fun newEngine(provider: AsrAssetProvider, factory: OfflineRecognizerFactory): OfflineAsrEngine =
        OfflineAsrEngine(
            assetProvider = provider,
            factory = factory,
            idleReleaseMs = 0L,
            clock = { 0L },
        )

    private fun waitUntil(timeoutMs: Long = 2_000L, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }
}
