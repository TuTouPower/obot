package com.obot.app.voice

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** t0176：已下载模型（私有目录+marker）优先短路，status 与 ensureReady 一致。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class AsrAssetProviderDownloadTest {
    private lateinit var provider: ApkAsrAssetProvider
    private lateinit var dir: File

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        dir = File(context.filesDir, "asr/${ApkAsrAssetProvider.ASSET_VERSION}")
        dir.deleteRecursively()
        dir.mkdirs()
        provider = ApkAsrAssetProvider(context)
    }

    @Test
    fun notDownloadedStatusAndEnsureReadyThrowsModelNotDownloaded() {
        // tokens 预置在位，隔离模型分支：无已下载模型且包内无模型资产时明确报未下载。
        File(dir, ApkAsrAssetProvider.TOKENS_FILE).writeText("fake tokens")
        val status = provider.status()
        assertFalse(status.ready)
        assertTrue(status.detail.orEmpty().contains("尚未下载"))
        try {
            provider.ensureReady()
            fail("expected MODEL_NOT_DOWNLOADED")
        } catch (error: AsrAssetException) {
            assertEquals(AsrError.MODEL_NOT_DOWNLOADED, error.error)
        }
    }

    @Test
    fun enginePropagatesModelNotDownloaded() {
        File(dir, ApkAsrAssetProvider.TOKENS_FILE).writeText("fake tokens")
        val engine = OfflineAsrEngine(
            assetProvider = provider,
            factory = OfflineRecognizerFactory { error("recognizer must not be created") },
        )
        val result = engine.transcribe(ByteArray(3200))
        assertTrue(result is AsrResult.Failure)
        assertEquals(AsrError.MODEL_NOT_DOWNLOADED, (result as AsrResult.Failure).error)
        engine.shutdown()
    }

    @Test
    fun downloadModelShortCircuitsWhenAlreadyReady() {
        val model = File(dir, ApkAsrAssetProvider.MODEL_FILE)
        model.writeBytes(byteArrayOf(9, 9, 9))
        File(dir, ApkAsrAssetProvider.TOKENS_FILE).writeText("fake tokens")
        File(dir, ApkAsrAssetProvider.MARKER_FILE).writeText(ApkAsrAssetProvider.ASSET_VERSION)
        val progress = mutableListOf<Int>()
        provider.downloadModel(onProgress = { progress += it })
        assertEquals(100, progress.last())
        assertEquals(3, model.readBytes().size)
    }

    @Test
    fun downloadedModelShortCircuitsStatusAndEnsureReady() {
        File(dir, ApkAsrAssetProvider.MODEL_FILE).writeBytes(byteArrayOf(1, 2, 3))
        File(dir, ApkAsrAssetProvider.TOKENS_FILE).writeText("fake tokens")
        File(dir, ApkAsrAssetProvider.MARKER_FILE).writeText(ApkAsrAssetProvider.ASSET_VERSION)

        assertTrue(provider.status().ready)
        val assets = provider.ensureReady()
        assertEquals(File(dir, ApkAsrAssetProvider.MODEL_FILE), assets.model)
        assertEquals(File(dir, ApkAsrAssetProvider.TOKENS_FILE), assets.tokens)
    }
}
