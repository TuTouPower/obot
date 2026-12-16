package com.obot.app.agent

import android.accessibilityservice.AccessibilityService
import com.obot.app.bridge.BleHidClient
import com.obot.app.bridge.HidTransport
import com.obot.app.bridge.LinkState
import com.obot.app.executor.PointerExecutor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** t0148：五项系统键经无障碍全局动作/音量步进分派，失败类型化回执；新动作护栏区域判定。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class PeripheralKeyActionsTest {

    private class FakeTransport(var mode: String = "ble_rel") : HidTransport {
        var state = LinkState.CONNECTED
        val sent = mutableListOf<String>()

        override fun write(line: String): String {
            if (line.startsWith("hello")) return "ok hello"
            val id = line.substringBefore(' ')
            val command = line.substringAfter(' ')
            sent.add(command)
            return if (command == "status") {
                """$id ok {"mode":"$mode","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false}"""
            } else {
                "$id ok"
            }
        }

        override fun state(): LinkState = state

        override fun close() {
            state = LinkState.DISCONNECTED
        }
    }

    private fun actuator(
        performed: MutableList<Int> = mutableListOf(),
        performOk: Boolean = true,
        volume: Triple<Int, Int, Int>? = Triple(5, 6, 15),
        pointer: PointerExecutor? = null,
    ): PeripheralActuator = PeripheralActuator(
        clientProvider = { null },
        pointerProvider = { pointer },
        textRouterProvider = { null },
        launcher = { LaunchOutcome.Failed("无法打开") },
        stop = HardStopController(),
        globalActionPerformer = { action ->
            performed += action
            performOk
        },
        volumeStepper = { up -> if (up) volume else volume?.let { Triple(it.first, it.first - 1, it.third) } },
    )

    @Test
    fun `recents notifications power dispatch to accessibility global actions`() {
        val performed = mutableListOf<Int>()
        val actuator = actuator(performed = performed)

        assertTrue(actuator.execute(AgentAction.Key("recents")).ok)
        assertTrue(actuator.execute(AgentAction.Key("notifications")).ok)
        assertTrue(actuator.execute(AgentAction.Key("power")).ok)

        assertEquals(
            listOf(
                AccessibilityService.GLOBAL_ACTION_RECENTS,
                AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS,
                AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN,
            ),
            performed,
        )
    }

    @Test
    fun `global action rejection returns typed failure`() {
        val actuator = actuator(performOk = false)
        val result = actuator.execute(AgentAction.Key("power"))
        assertFalse(result.ok)
        assertEquals(ActionErrorCode.EXECUTION_FAILED, result.error?.code)
        assertTrue(result.reason.contains("无障碍"))
    }

    @Test
    fun `volume keys step and read back honest volume`() {
        val actuator = actuator(volume = Triple(5, 6, 15))

        val up = actuator.execute(AgentAction.Key("volume_up"))
        assertTrue(up.ok)
        assertEquals("媒体流音量 5->6（上限 15）", up.reason)

        val down = actuator.execute(AgentAction.Key("volume_down"))
        assertTrue(down.ok)
        assertEquals("媒体流音量 5->4（上限 15）", down.reason)
    }

    @Test
    fun `volume at ceiling returns typed failure instead of false success`() {
        val actuator = actuator(volume = Triple(15, 15, 15))
        val result = actuator.execute(AgentAction.Key("volume_up"))
        assertFalse(result.ok)
        assertEquals(ActionErrorCode.EXECUTION_FAILED, result.error?.code)
        assertTrue(result.reason.contains("上限"))
    }

    @Test
    fun `volume service unavailable returns typed failure`() {
        val actuator = actuator(volume = null)
        val result = actuator.execute(AgentAction.Key("volume_up"))
        assertFalse(result.ok)
        assertEquals(ActionErrorCode.EXECUTION_FAILED, result.error?.code)
        assertTrue(result.reason.contains("不可用"))
    }

    @Test
    fun `pinch on ble_rel surfaces ACTION_UNSUPPORTED from actuator`() {
        val transport = FakeTransport(mode = "ble_rel")
        val client = BleHidClient(transport, maxPending = 8)
        client.connect()
        val executor = PointerExecutor(client = client, sleeper = { }, systemBleHidReadyProvider = { true })
        val actuator = actuator(pointer = executor)

        val result = actuator.execute(AgentAction.Pinch(500, 500, directionIn = true, magnitude = "short"))
        assertFalse(result.ok)
        assertEquals(ActionErrorCode.ACTION_UNSUPPORTED, result.error?.code)
        assertTrue(transport.sent.none { it.contains("pinch") })
    }

    @Test
    fun `guardrail regions cover pinch double tap and drag`() {
        val region = NormalizedRect(400, 400, 600, 600)
        assertTrue(ActionGuardrailState.targetsAnyRegion(AgentAction.Pinch(500, 500, true, "short"), listOf(region)))
        assertTrue(ActionGuardrailState.targetsAnyRegion(AgentAction.DoubleTap(500, 500), listOf(region)))
        assertTrue(ActionGuardrailState.targetsAnyRegion(AgentAction.Drag(100, 500, 900, 500), listOf(region)))
        assertFalse(ActionGuardrailState.targetsAnyRegion(AgentAction.Pinch(100, 100, true, "short"), listOf(region)))
        assertFalse(ActionGuardrailState.isAllowedOnSelfApp(AgentAction.Pinch(500, 500, true, "short")))
        assertFalse(ActionGuardrailState.isAllowedOnSelfApp(AgentAction.Drag(100, 100, 500, 500)))
    }
}
