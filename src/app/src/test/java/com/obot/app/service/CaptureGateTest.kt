package com.obot.app.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureGateInlinedTest {
    @Test
    fun `captures only when interactive and unlocked`() {
        assertTrue(ObotAccessibilityService.shouldCapture(isInteractive = true, isKeyguardLocked = false))
        assertFalse(ObotAccessibilityService.shouldCapture(isInteractive = true, isKeyguardLocked = true))
        assertFalse(ObotAccessibilityService.shouldCapture(isInteractive = false, isKeyguardLocked = false))
        assertFalse(ObotAccessibilityService.shouldCapture(isInteractive = false, isKeyguardLocked = true))
    }
}
