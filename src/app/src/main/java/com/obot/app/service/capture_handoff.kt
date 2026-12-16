package com.obot.app.service

import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.graphics.Bitmap

/**
 * Converts a screenshot result into an owned software bitmap. The hardware buffer is always
 * closed, even when the capture is no longer active or decoding fails.
 */
internal fun captureFromScreenshot(result: ScreenshotResult, active: Boolean): Bitmap? =
    result.hardwareBuffer.use { buffer ->
        if (!active) return@use null
        runCatching {
            val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                ?: return@runCatching null
            try {
                hardware.copy(Bitmap.Config.ARGB_8888, false)
            } finally {
                hardware.recycle()
            }
        }.getOrNull()
    }
