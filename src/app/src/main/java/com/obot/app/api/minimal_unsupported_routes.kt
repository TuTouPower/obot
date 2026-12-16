package com.obot.app.api

/**
 * 极简运行时模式下不可用的端点族：依赖端侧自主任务循环、模型配置、唤醒词与
 * 语音识别的路由在极简模式回 501 `UNSUPPORTED_IN_MINIMAL_MODE`。
 * `POST /v1/tasks/stop` 为全局急停入口，两种模式下都必须放行；
 * 调用方须先按 ROUTE_SPECS 校验路径存在性与方法许可（404/405 优先于 501）。
 */
internal object MinimalUnsupportedRoutes {
    private val topLevelSegments = setOf("tasks", "vlm-profiles", "wake-words")
    private val voiceSegments = setOf("listen", "transcript")

    fun matches(v1: List<String>): Boolean {
        if (v1.isEmpty()) return false
        if (v1 == listOf("tasks", "stop")) return false
        if (v1.first() == "voice") return v1.size == 2 && v1[1] in voiceSegments
        return v1.first() in topLevelSegments
    }
}
