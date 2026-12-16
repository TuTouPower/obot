package com.obot.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** t0151：通知内存环形缓存的有界淘汰与过滤查询（纯内存，不落盘）。 */
class ObotNotificationCacheTest {

    @Before
    fun setUp() {
        ObotNotificationCache.clear()
    }

    private fun record(id: Int, pkg: String, atMs: Long, text: String = "t$id") =
        ObotNotificationRecord(id = id, packageName = pkg, title = "标题$id", text = text, postedAtMs = atMs)

    @Test
    fun `query returns newest first filtered by package and since`() {
        ObotNotificationCache.add(record(1, "com.tencent.mm", 100L))
        ObotNotificationCache.add(record(2, "com.other.app", 200L))
        ObotNotificationCache.add(record(3, "com.tencent.mm", 300L))

        assertEquals(listOf(3, 2, 1), ObotNotificationCache.query(null, null, 10).map { it.id })
        assertEquals(listOf(3, 1), ObotNotificationCache.query("com.tencent.mm", null, 10).map { it.id })
        assertEquals(listOf(3, 2), ObotNotificationCache.query(null, 200L, 10).map { it.id })
        assertEquals(listOf(3), ObotNotificationCache.query(null, null, 1).map { it.id })
    }

    @Test
    fun `capacity evicts oldest entries`() {
        repeat(ObotNotificationCache.CAPACITY + 20) { index ->
            ObotNotificationCache.add(record(index, "com.example.app", index.toLong()))
        }
        assertEquals(ObotNotificationCache.CAPACITY, ObotNotificationCache.size())
        val all = ObotNotificationCache.query(null, null, ObotNotificationCache.CAPACITY)
        assertEquals(ObotNotificationCache.CAPACITY - 1 + 20, all.first().id)
        assertTrue(all.none { it.id < 20 })
    }

    @Test
    fun `concurrent adds stay bounded and queries stay consistent`() {
        val threads = (0 until 4).map { threadIndex ->
            Thread {
                repeat(250) { index ->
                    ObotNotificationCache.add(
                        record(threadIndex * 1000 + index, "com.example.$threadIndex", index.toLong()),
                    )
                    ObotNotificationCache.query(null, null, 10)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(ObotNotificationCache.CAPACITY, ObotNotificationCache.size())
        val all = ObotNotificationCache.query(null, null, ObotNotificationCache.CAPACITY)
        assertEquals(ObotNotificationCache.CAPACITY, all.size)
        assertTrue(all.zipWithNext().all { (a, b) -> a.postedAtMs >= b.postedAtMs })
    }

    @Test
    fun `clear empties the cache`() {
        ObotNotificationCache.add(record(1, "com.example.app", 1L))
        ObotNotificationCache.clear()
        assertEquals(0, ObotNotificationCache.size())
        assertTrue(ObotNotificationCache.query(null, null, 10).isEmpty())
    }
}
