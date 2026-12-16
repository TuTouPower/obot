package com.obot.app.voice

import com.obot.app.agent.VoiceSourceMode
import com.obot.app.bridge.HidMicState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceRoutingPolicyTest {

    @Test
    fun `usePhoneMic covers every mode connection and mic state combination`() {
        // 强制手机麦：全部组合均走手机麦。
        for (connected in listOf(true, false)) {
            for (micState in HidMicState.entries) {
                assertTrue(
                    "PHONE connected=$connected mic=$micState",
                    VoiceRoutingPolicy.usePhoneMic(VoiceSourceMode.PHONE, connected, micState),
                )
            }
        }
        // 强制板载麦：全部组合均不走手机麦（无外接麦时由体检显式提示不可用）。
        for (connected in listOf(true, false)) {
            for (micState in HidMicState.entries) {
                assertFalse(
                    "PERIPHERAL connected=$connected mic=$micState",
                    VoiceRoutingPolicy.usePhoneMic(VoiceSourceMode.PERIPHERAL, connected, micState),
                )
            }
        }
        // 自动跟随：仅断连或已连接无麦时走手机麦；已连接板载麦/未知形态走板载。
        assertTrue(VoiceRoutingPolicy.usePhoneMic(VoiceSourceMode.AUTO, connected = true, HidMicState.ABSENT))
        assertFalse(VoiceRoutingPolicy.usePhoneMic(VoiceSourceMode.AUTO, connected = true, HidMicState.READY))
        assertFalse(VoiceRoutingPolicy.usePhoneMic(VoiceSourceMode.AUTO, connected = true, HidMicState.UNKNOWN))
        for (micState in HidMicState.entries) {
            assertTrue(
                "AUTO disconnected mic=$micState",
                VoiceRoutingPolicy.usePhoneMic(VoiceSourceMode.AUTO, connected = false, micState),
            )
        }
    }

    @Test
    fun `micBadgeLabel is empty when disconnected and mirrors mic state when connected`() {
        for (micState in HidMicState.entries) {
            assertEquals("", VoiceRoutingPolicy.micBadgeLabel(connected = false, micState))
        }
        assertEquals(" · 无麦", VoiceRoutingPolicy.micBadgeLabel(connected = true, HidMicState.ABSENT))
        assertEquals(" · 板载麦", VoiceRoutingPolicy.micBadgeLabel(connected = true, HidMicState.READY))
        assertEquals("", VoiceRoutingPolicy.micBadgeLabel(connected = true, HidMicState.UNKNOWN))
    }
}
