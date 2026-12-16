package com.obot.app.service

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** `GET /v1/screenshot` 的短边缩放与 JPEG quality 直出编码走同一条生产编码策略。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [32])
class ScreenshotQualityTest {
    private fun checkerboard(): Bitmap {
        val bitmap = Bitmap.createBitmap(480, 900, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        val cell = 6
        for (y in 0 until bitmap.height step cell) {
            for (x in 0 until bitmap.width step cell) {
                paint.color = if (((x / cell) + (y / cell)) % 2 == 0) Color.BLACK else Color.WHITE
                canvas.drawRect(x.toFloat(), y.toFloat(), (x + cell).toFloat(), (y + cell).toFloat(), paint)
            }
        }
        return bitmap
    }

    @Test
    fun `quality bounds drive encoded size while short side stays constrained`() {
        val bitmap = checkerboard()
        val low = ScreenshotScalePolicy.encodeByShortSide(bitmap, maxShortSidePx = 360, jpegQuality = 40)
        val high = ScreenshotScalePolicy.encodeByShortSide(bitmap, maxShortSidePx = 360, jpegQuality = 95)
        assertNotNull(low)
        assertNotNull(high)
        assertTrue("quality 95 应比 40 保留更多细节", high!!.jpeg.size > low!!.jpeg.size)

        val decoded = BitmapFactory.decodeByteArray(low.jpeg, 0, low.jpeg.size)
        assertNotNull("输出必须是可解码 JPEG", decoded)
        assertEquals(360, minOf(decoded.width, decoded.height))
        // 原始屏幕宽高元数据保持不变，供客户端换算归一化坐标。
        assertEquals(480, low.screenWidth)
        assertEquals(900, low.screenHeight)
    }

    @Test
    fun `quality outside supported range is clamped instead of failing encoding`() {
        val bitmap = checkerboard()
        val clamped = ScreenshotScalePolicy.encodeByShortSide(bitmap, maxShortSidePx = 480, jpegQuality = 5)
        assertNotNull(clamped)
        val decoded = BitmapFactory.decodeByteArray(clamped!!.jpeg, 0, clamped.jpeg.size)
        assertNotNull(decoded)
    }
}
