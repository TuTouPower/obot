package com.obot.app.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/** 单条通知内存记录；仅驻留进程内存，进程退出即销毁，严禁落盘。 */
internal data class ObotNotificationRecord(
    val id: Int,
    val packageName: String,
    val title: String,
    val text: String,
    val postedAtMs: Long,
)

/** 有界环形缓存（最近 100 条，超出淘汰最旧）；纯内存语义，便于宿主单测。 */
internal object ObotNotificationCache {
    const val CAPACITY = 100

    private val lock = Any()
    private val records = ArrayDeque<ObotNotificationRecord>()

    fun add(record: ObotNotificationRecord) {
        synchronized(lock) {
            records.addLast(record)
            while (records.size > CAPACITY) records.removeFirst()
        }
    }

    fun query(packageName: String?, sinceMs: Long?, limit: Int): List<ObotNotificationRecord> {
        synchronized(lock) {
            return records
                .filter { (packageName == null || it.packageName == packageName) && (sinceMs == null || it.postedAtMs >= sinceMs) }
                .sortedByDescending { it.postedAtMs }
                .take(limit.coerceIn(1, CAPACITY))
        }
    }

    fun clear() {
        synchronized(lock) {
            records.clear()
        }
    }

    fun size(): Int = synchronized(lock) { records.size }
}

/**
 * 可选通知使用权监听服务（t0151）：用户未在系统设置授予「通知使用权」时
 * 系统不会绑定本服务，主流程不受影响；`GET /v1/notifications` 未开时回
 * 统一缺权结构（403 `PERMISSION_REQUIRED`，拉起目标为通知使用权设置页）。
 */
class ObotNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        runCatching {
            activeNotifications?.forEach { sbn -> record(sbn) }
        }
    }

    override fun onListenerDisconnected() {
        connected = false
        // 撤销授权即清缓存：无使用权状态下历史记录不可再经 API 读出。
        ObotNotificationCache.clear()
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        sbn?.let { record(it) }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
        // 缓存保留历史行（读取面是近期到达记录而非当前通知栏镜像），不做删除。
    }

    private fun record(sbn: StatusBarNotification) {
        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        ObotNotificationCache.add(
            ObotNotificationRecord(
                id = sbn.id,
                packageName = sbn.packageName.orEmpty(),
                title = title,
                text = text,
                postedAtMs = sbn.postTime,
            ),
        )
    }

    companion object {
        @Volatile
        private var connected: Boolean = false

        fun isConnected(): Boolean = connected
    }
}
