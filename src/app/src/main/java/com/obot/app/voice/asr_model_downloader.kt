package com.obot.app.voice

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * ASR 模型固定 URL 下载：流式落 .part、SHA-256 校验通过后留待调用方原子重命名。
 * 校验失败/取消/网络失败均删除 .part 并抛 [AsrAssetException]，不留正式模型文件。
 */
internal class AsrModelDownloader {

    fun downloadToPart(
        url: String,
        partFile: File,
        expectedSha256: String,
        expectedBytes: Long = -1L,
        maxDurationMs: Long = DEFAULT_MAX_DURATION_MS,
        clock: () -> Long = { System.currentTimeMillis() },
        onProgress: (Int) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ) {
        partFile.parentFile?.mkdirs()
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "obot-asr-model-downloader")
        }
        try {
            connection.connect()
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw AsrAssetException(
                    AsrError.DOWNLOAD_FAILED,
                    "模型下载失败：HTTP ${connection.responseCode}",
                )
            }
            val total = connection.contentLengthLong
            if (expectedBytes > 0 && total > expectedBytes) {
                throw AsrAssetException(
                    AsrError.DOWNLOAD_FAILED,
                    "模型文件大小异常：期望不超过 $expectedBytes 字节，服务器声明 $total 字节",
                )
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            val startedAt = clock()
            connection.inputStream.use { input ->
                partFile.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (isCancelled()) {
                            throw AsrAssetException(AsrError.CANCELLED, "模型下载已取消")
                        }
                        if (clock() - startedAt > maxDurationMs) {
                            throw AsrAssetException(AsrError.DOWNLOAD_FAILED, "模型下载超时")
                        }
                        val read = input.read(buffer)
                        if (read <= 0) break
                        downloaded += read
                        if (expectedBytes > 0 && downloaded > expectedBytes) {
                            throw AsrAssetException(
                                AsrError.DOWNLOAD_FAILED,
                                "模型下载超过期望大小 $expectedBytes 字节",
                            )
                        }
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                        onProgress(if (total > 0) (downloaded * 100 / total).toInt() else -1)
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            if (!actual.equals(expectedSha256, ignoreCase = true)) {
                throw AsrAssetException(
                    AsrError.ASSET_CHECKSUM,
                    "下载模型 SHA-256 不匹配：$actual",
                )
            }
            onProgress(100)
        } catch (error: AsrAssetException) {
            partFile.delete()
            throw error
        } catch (error: Exception) {
            partFile.delete()
            throw AsrAssetException(
                AsrError.DOWNLOAD_FAILED,
                "模型下载失败：${error.message ?: error.javaClass.simpleName}",
            )
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 30_000
        const val DEFAULT_MAX_DURATION_MS = 10 * 60_000L
    }
}
