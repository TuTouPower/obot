package com.obot.app.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** t0169：FLAG_SECURE 窗口黑帧（OEM 返回成功帧而非错误码）须分类为受保护帧。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class ScreenshotSecureFrameTest {
    @Test
    fun allZeroSampleIsBlackContent() {
        assertTrue(ScreenshotScalePolicy.isAllBlackContent(ByteArray(96)))
    }

    @Test
    fun anyNonZeroSampleIsNotBlackContent() {
        val sample = ByteArray(96).also { it[42] = 7 }
        assertFalse(ScreenshotScalePolicy.isAllBlackContent(sample))
    }

    @Test
    fun nullOrEmptySampleIsNotBlackContent() {
        assertFalse(ScreenshotScalePolicy.isAllBlackContent(null))
        assertFalse(ScreenshotScalePolicy.isAllBlackContent(ByteArray(0)))
    }
}
