package com.obot.app.voice

import com.obot.app.agent.VoiceSourceMode
import com.obot.app.bridge.HidMicState

/**
 * 双外设形态收音路由的单一事实来源：宿主、主页、语音对话框、体检与设置页
 * 不得再各写一份「强制手机麦或自动跟随无麦/断连」判定与徽章后缀。
 */
internal object VoiceRoutingPolicy {

    fun usePhoneMic(mode: VoiceSourceMode, connected: Boolean, micState: HidMicState): Boolean = when (mode) {
        VoiceSourceMode.PHONE -> true
        VoiceSourceMode.PERIPHERAL -> false
        VoiceSourceMode.AUTO -> !connected || micState == HidMicState.ABSENT
    }

    /** 外设徽章的麦克风后缀；未连接（含未知形态）不带后缀。 */
    fun micBadgeLabel(connected: Boolean, micState: HidMicState): String = when {
        !connected -> ""
        micState == HidMicState.ABSENT -> " · 无麦"
        micState == HidMicState.READY -> " · 板载麦"
        else -> ""
    }
}
