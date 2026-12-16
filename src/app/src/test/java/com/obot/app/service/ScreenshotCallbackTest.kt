package com.obot.app.service

import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.graphics.ColorSpace
import android.hardware.HardwareBuffer
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ScreenshotCallbackTest {

    private fun buffer(): HardwareBuffer = HardwareBuffer.create(
        4,
        4,
        HardwareBuffer.RGBA_8888,
        1,
        HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE,
    )

    private fun result(buffer: HardwareBuffer): ScreenshotResult {
        val constructor = ScreenshotResult::class.java.getDeclaredConstructor(
            HardwareBuffer::class.java,
            ColorSpace::class.java,
            Long::class.javaPrimitiveType,
        )
        constructor.isAccessible = true
        return constructor.newInstance(buffer, ColorSpace.get(ColorSpace.Named.SRGB), 0L)
    }

    @Test
    fun `inactive capture closes the hardware buffer and delivers nothing`() {
        val hardware = buffer()

        assertNull(captureFromScreenshot(result(hardware), active = false))
        assertTrue(hardware.isClosed)
    }

    @Test
    fun `conversion failure still closes the hardware buffer`() {
        val hardware = buffer()

        captureFromScreenshot(result(hardware), active = true)

        assertTrue(hardware.isClosed)
    }
}
