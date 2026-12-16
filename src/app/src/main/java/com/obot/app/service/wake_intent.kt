package com.obot.app.service

import android.content.Intent
import android.hardware.usb.UsbManager
import android.nfc.NfcAdapter

internal enum class WakeTrigger { NFC, USB, NONE }

internal object WakeIntentRouter {
    private const val WAKE_SCHEME = "obot"
    private const val WAKE_HOST = "wake"

    fun from(intent: Intent?): WakeTrigger {
        if (intent == null) return WakeTrigger.NONE
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) return WakeTrigger.USB
        val data = intent.data ?: return WakeTrigger.NONE
        if (!WAKE_SCHEME.equals(data.scheme, ignoreCase = true)) return WakeTrigger.NONE
        if (!WAKE_HOST.equals(data.host, ignoreCase = true)) return WakeTrigger.NONE
        return when (intent.action) {
            NfcAdapter.ACTION_NDEF_DISCOVERED,
            NfcAdapter.ACTION_TAG_DISCOVERED,
            Intent.ACTION_VIEW -> WakeTrigger.NFC
            else -> WakeTrigger.NONE
        }
    }
}
