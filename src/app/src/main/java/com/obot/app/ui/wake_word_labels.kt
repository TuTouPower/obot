package com.obot.app.ui

/** 将外设协议中的底层唤醒词 ID 映射为界面展示用的中文/友好名称，未知词原样回退。 */
internal object WakeWordLabels {
    private val LABELS = mapOf(
        "nihaoxiaozhi" to "你好小智",
        "sophia" to "Sophia",
        "hiandy" to "Hi Andy",
        "hijason" to "Hi Jason",
        "hijoy" to "Hi Joy",
        "hitelly" to "Hi Telly",
        "hijolly" to "Hi Jolly",
        "xiaoyutongxue" to "小宇同学",
        "haixiaoou" to "嗨小欧",
        "haixiaoxiang" to "嗨小象",
        "haixiaowu" to "Hi 小巫",
        "hixiaoxing" to "Hi 小星",
        "himiaomiao" to "Hi 喵喵",
    )

    fun displayName(wordId: String): String {
        val trimmed = wordId.trim()
        if (trimmed.isEmpty()) return ""
        return LABELS[trimmed] ?: LABELS[trimmed.lowercase()] ?: trimmed
    }
}
