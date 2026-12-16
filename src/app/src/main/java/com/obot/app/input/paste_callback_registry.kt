package com.obot.app.input

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 瞬态页关闭回调按请求号索引：多段中文连续粘贴时互不覆盖。
 */
object PasteCallbackRegistry {
    private val callbacks = ConcurrentHashMap<Int, () -> Unit>()
    private val nextId = AtomicInteger(1)

    fun register(callback: () -> Unit): Int {
        val id = nextId.getAndIncrement()
        callbacks[id] = callback
        return id
    }

    fun fire(requestId: Int) {
        callbacks.remove(requestId)?.invoke()
    }

    fun cancel(requestId: Int) {
        callbacks.remove(requestId)
    }

    fun pendingCount(): Int = callbacks.size
}
