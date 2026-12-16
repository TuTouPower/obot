package com.obot.app.bridge

import com.obot.app.agent.PeripheralStatusSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖真机复现的 HOGP 建链退让窗口与手动断开中断在途恢复回归：
 * - 默认退让与 ACL 释放窗口覆盖实测 HOGP 加密挂载耗时（>1.87s）与 Android 1s L2CAP 拆链；
 * - releaseGattSession 后先等旧 ACL 拆净再 nudge HidHost，避免撞死 BTA_HH_W4_CONN_ST；
 * - shouldContinue 置 false 时立即中止退让与脑裂重连，不再幽灵回连。
 */
class BleHogpRecoveryTimingTest {
    @Test
    fun `default hogp policy covers real device encryption window and acl teardown settle`() {
        val policy = BleHogpPolicy.DEFAULT
        assertTrue("HOGP 优先退让应大于实测 1.87s 建链耗时", policy.hogpPriorityYieldMs >= 3_000L)
        assertTrue("释放 GATT 后应等待 Android L2CAP 1s 拆链再 nudge", policy.aclTeardownBeforeNudgeMs >= 1_000L)
        assertTrue("释放后应给足系统 HOGP 挂载窗口", policy.aclReleaseWindowMs >= 4_000L)
    }

    @Test
    fun `recoverSplitBrainIfNeeded skips redundant nudge when hid mounts during teardown wait`() {
        var mounted = false
        var nudgeCalls = 0
        val coordinator = BleHogpCoordinator(
            policy = BleHogpPolicy(
                hogpPriorityYieldMs = 0L,
                pollIntervalMs = 100L,
                splitBrainSettleWaitMs = 0L,
                aclTeardownBeforeNudgeMs = 300L,
                aclReleaseWindowMs = 500L,
                maxSplitBrainRecoveries = 1,
            ),
            isHidInputMounted = { mounted },
            nudgeHidHost = { nudgeCalls += 1 },
            sleeper = { mounted = true },
        )
        val split = PeripheralStatusSnapshot(connected = true, hidReady = false, bleHidReady = false, mode = HidMode.BLE_REL)
        val recovered = coordinator.recoverSplitBrainIfNeeded(
            initial = split,
            pollCurrentSnapshot = { split },
            releaseGattSession = {},
            reconnectGattSession = { split.copy(hidReady = true, bleHidReady = true, mode = HidMode.BLE_ABS) },
        )
        assertTrue(recovered.hidReady)
        assertEquals("拆链等待期间 HOGP 已挂载时无需再 nudge", 0, nudgeCalls)
    }

    @Test
    fun `recoverSplitBrainIfNeeded waits for acl teardown before nudging hid host`() {
        val events = mutableListOf<String>()
        var mounted = false
        val coordinator = BleHogpCoordinator(
            policy = BleHogpPolicy(
                hogpPriorityYieldMs = 0L,
                pollIntervalMs = 100L,
                splitBrainSettleWaitMs = 0L,
                aclTeardownBeforeNudgeMs = 300L,
                aclReleaseWindowMs = 500L,
                maxSplitBrainRecoveries = 1,
            ),
            isHidInputMounted = { mounted },
            nudgeHidHost = {
                events += "nudge"
                mounted = true
            },
            sleeper = { ms -> events += "sleep:$ms" },
        )
        val split = PeripheralStatusSnapshot(connected = true, hidReady = false, bleHidReady = false, mode = HidMode.BLE_REL)
        val recovered = coordinator.recoverSplitBrainIfNeeded(
            initial = split,
            pollCurrentSnapshot = { split },
            releaseGattSession = { events += "release" },
            reconnectGattSession = { split.copy(hidReady = true, bleHidReady = true, mode = HidMode.BLE_ABS) },
        )
        assertTrue(recovered.hidReady)
        assertEquals(listOf("release", "sleep:100", "sleep:100", "sleep:100", "nudge"), events)
    }

    @Test
    fun `manual disconnect cancels in-flight hogp yield and split-brain recovery without reconnecting`() {
        var keepGoing = true
        var reconnectCalls = 0
        var nudgeCalls = 0
        var sleepCalls = 0
        val coordinator = BleHogpCoordinator(
            policy = BleHogpPolicy(
                hogpPriorityYieldMs = 500L,
                pollIntervalMs = 100L,
                splitBrainSettleWaitMs = 200L,
                aclTeardownBeforeNudgeMs = 200L,
                aclReleaseWindowMs = 500L,
                maxSplitBrainRecoveries = 2,
            ),
            isHidInputMounted = { false },
            nudgeHidHost = { nudgeCalls += 1 },
            sleeper = {
                sleepCalls += 1
                keepGoing = false
            },
            shouldContinue = { keepGoing },
        )
        coordinator.yieldForSystemHogpBeforeGatt()
        assertEquals("中断前仅应 nudge 一次", 1, nudgeCalls)
        assertEquals("中断后应在首轮轮询即退出退让，不再走完 500ms 轮询", 1, sleepCalls)

        keepGoing = true
        sleepCalls = 0
        val split = PeripheralStatusSnapshot(connected = true, hidReady = false, bleHidReady = false, mode = HidMode.BLE_REL)
        coordinator.recoverSplitBrainIfNeeded(
            initial = split,
            pollCurrentSnapshot = { split },
            releaseGattSession = {},
            reconnectGattSession = {
                reconnectCalls += 1
                split
            },
        )
        assertEquals("手动断开中断恢复后不得再次触发 reconnectGattSession", 0, reconnectCalls)
        assertEquals("脑裂等待阶段被中断应在首轮轮询即退出", 1, sleepCalls)
    }
}
