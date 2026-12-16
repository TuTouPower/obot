package com.obot.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class HardStopTest {
    @Test
    fun `trigger elapsed reflects time spent in cancel callbacks`() {
        val clock = AtomicLong(1_000L)
        val controller = HardStopController { clock.get() }
        controller.register { clock.addAndGet(1_500L); Unit }
        val elapsed = controller.trigger()
        assertEquals(1_500L, elapsed)
        assertTrue(controller.isStopped())
    }

    @Test
    fun `registering after stop cancels immediately and unregister works`() {
        val controller = HardStopController()
        var late = 0
        var removed = 0
        val removable: () -> Unit = { removed++ }
        controller.register(removable)
        controller.unregister(removable)
        controller.trigger()
        controller.register { late++; Unit }
        assertEquals(1, late)
        assertEquals(0, removed)
        assertTrue(controller.isStopped())
    }

    @Test
    fun `concurrent register and trigger never drops cancellation`() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(400) {
                val controller = HardStopController()
                val gate = CountDownLatch(1)
                val cancelled = AtomicInteger(0)
                val f1 = pool.submit {
                    gate.await(2, TimeUnit.SECONDS)
                    controller.register { cancelled.incrementAndGet() }
                }
                val f2 = pool.submit {
                    gate.await(2, TimeUnit.SECONDS)
                    controller.trigger()
                }
                gate.countDown()
                f1.get(2, TimeUnit.SECONDS)
                f2.get(2, TimeUnit.SECONDS)
                assertEquals("Every callback registered concurrently with trigger must be cancelled", 1, cancelled.get())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `hub releases installed hid control`() {
        var released = 0
        AgentStopHub.installHid(object : HidControl {
            override fun releaseAll() { released++ }
        })
        AgentStopHub.controller().reset()
        AgentStopHub.hardStop()
        assertEquals(1, released)
    }
}
