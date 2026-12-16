package com.obot.app.service

import android.content.Intent
import android.hardware.usb.UsbManager
import android.net.Uri
import android.nfc.NfcAdapter
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class WakeIntentRouterTest {
    @Test
    fun `wake uri and usb attachment route to wake triggers`() {
        val uri = Uri.parse("obot://wake")
        assertEquals(WakeTrigger.NFC, WakeIntentRouter.from(Intent(Intent.ACTION_VIEW, uri)))
        assertEquals(WakeTrigger.NFC, WakeIntentRouter.from(Intent(NfcAdapter.ACTION_NDEF_DISCOVERED, uri)))
        assertEquals(WakeTrigger.USB, WakeIntentRouter.from(Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED)))
    }

    @Test
    fun `unrelated intents are ignored`() {
        assertEquals(WakeTrigger.NONE, WakeIntentRouter.from(null))
        assertEquals(WakeTrigger.NONE, WakeIntentRouter.from(Intent(Intent.ACTION_MAIN)))
        assertEquals(
            WakeTrigger.NONE,
            WakeIntentRouter.from(Intent(Intent.ACTION_VIEW, Uri.parse("obot://other")))
        )
        assertEquals(
            WakeTrigger.NONE,
            WakeIntentRouter.from(Intent(NfcAdapter.ACTION_NDEF_DISCOVERED, Uri.parse("https://example.com")))
        )
    }
}
