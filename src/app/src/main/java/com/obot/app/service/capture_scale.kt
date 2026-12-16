package com.obot.app.service

import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlin.math.roundToInt

internal data class JpegFrame(
    val jpeg: ByteArray,
    val screenWidth: Int,
    val screenHeight: Int,
    val contentSample: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is JpegFrame) return false
        return jpeg.contentEquals(other.jpeg) &&
            screenWidth == other.screenWidth &&
            screenHeight == other.screenHeight &&
            contentSample.contentEquals(other.contentSample)
    }

    override fun hashCode(): Int {
        var result = jpeg.contentHashCode()
        result = 31 * result + screenWidth
        result = 31 * result + screenHeight
        result = 31 * result + (contentSample?.contentHashCode() ?: 0)
        return result
    }
}

/** 端侧模型按需截图的分辨率缩放与 JPEG 编码策略（只缩不放，保持原始屏幕宽高元数据）。 */
internal object ScreenshotScalePolicy {
    const val DEFAULT_JPEG_QUALITY = 75
    const val MIN_JPEG_QUALITY = 40
    const val MAX_JPEG_QUALITY = 95
    private const val SAMPLE_COLS = 8
    private const val SAMPLE_ROWS = 12
    private const val CONTENT_LEFT_FRAC = 0.05f
    private const val CONTENT_RIGHT_FRAC = 0.94f
    private const val CONTENT_TOP_FRAC = 0.18f
    private const val CONTENT_BOTTOM_FRAC = 0.86f

    fun scaleByShortSide(width: Int, height: Int, maxShortSidePx: Int): Pair<Int, Int> =
        scaleByReferenceEdge(width, height, minOf(width, height), maxShortSidePx)

    fun encodeByShortSide(
        bitmap: Bitmap,
        maxShortSidePx: Int,
        jpegQuality: Int = DEFAULT_JPEG_QUALITY,
    ): JpegFrame? {
        val (targetWidth, targetHeight) = scaleByShortSide(bitmap.width, bitmap.height, maxShortSidePx)
        return encodeWithTargetSize(bitmap, targetWidth, targetHeight, jpegQuality)
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /**
     * 内容区采样全黑判定：部分 OEM 对 FLAG_SECURE 窗口的无障碍截图返回黑帧成功而非错误码，
     * 此时全黑采样按受保护帧处置（误判代价为停手提示，不会误操作）。
     */
    fun isAllBlackContent(sample: ByteArray?): Boolean =
        sample != null && sample.isNotEmpty() && sample.all { it.toInt() == 0 }

    /** 提取内容主区（避开顶栏、底栏与右侧滚动条边缘）8×12 灰度采样，用于区分真实翻页与边缘微变。 */
    fun computeContentSample(bitmap: Bitmap): ByteArray? {
        if (bitmap.width <= 0 || bitmap.height <= 0 || bitmap.isRecycled) return null
        val out = ByteArray(SAMPLE_COLS * SAMPLE_ROWS)
        val w = bitmap.width
        val h = bitmap.height
        val xStart = w * CONTENT_LEFT_FRAC
        val xSpan = w * (CONTENT_RIGHT_FRAC - CONTENT_LEFT_FRAC)
        val yStart = h * CONTENT_TOP_FRAC
        val ySpan = h * (CONTENT_BOTTOM_FRAC - CONTENT_TOP_FRAC)
        var idx = 0
        for (row in 0 until SAMPLE_ROWS) {
            val py = (yStart + ySpan * (row + 0.5f) / SAMPLE_ROWS).roundToInt().coerceIn(0, h - 1)
            for (col in 0 until SAMPLE_COLS) {
                val px = (xStart + xSpan * (col + 0.5f) / SAMPLE_COLS).roundToInt().coerceIn(0, w - 1)
                val pixel = bitmap.getPixel(px, py)
                val luma = (299 * Color.red(pixel) + 587 * Color.green(pixel) + 114 * Color.blue(pixel)) / 1000
                out[idx++] = luma.coerceIn(0, 255).toByte()
            }
        }
        return out
    }

    private fun encodeWithTargetSize(
        bitmap: Bitmap,
        targetWidth: Int,
        targetHeight: Int,
        jpegQuality: Int,
    ): JpegFrame? {
        val scaled = if (targetWidth != bitmap.width || targetHeight != bitmap.height) {
            Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
        } else {
            bitmap
        }
        val quality = jpegQuality.coerceIn(MIN_JPEG_QUALITY, MAX_JPEG_QUALITY)
        return try {
            val jpeg = ByteArrayOutputStream()
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, jpeg)) return null
            val contentSample = computeContentSample(scaled)
            JpegFrame(jpeg.toByteArray(), bitmap.width, bitmap.height, contentSample)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    private fun scaleByReferenceEdge(
        width: Int,
        height: Int,
        referenceEdge: Int,
        maxEdgePx: Int,
    ): Pair<Int, Int> {
        if (width <= 0 || height <= 0 || maxEdgePx <= 0 || referenceEdge <= maxEdgePx) {
            return width to height
        }
        val ratio = maxEdgePx.toFloat() / referenceEdge.toFloat()
        val scaledWidth = (width * ratio).roundToInt().coerceAtLeast(1)
        val scaledHeight = (height * ratio).roundToInt().coerceAtLeast(1)
        return scaledWidth to scaledHeight
    }
}
