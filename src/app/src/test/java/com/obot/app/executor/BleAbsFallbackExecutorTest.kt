package com.obot.app.executor

import com.obot.app.bridge.BleHidClient
import com.obot.app.bridge.HidTransport
import com.obot.app.bridge.LinkState
import com.obot.app.bridge.PeripheralIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class BleAbsFallbackExecutorTest {

    private class FakeDualBleTransport(
        var usbMounted: Boolean = false,
        var bleAbsCapable: Boolean = true,
        var bleAbsActive: Boolean = true,
        var touchSubscribed: Boolean = true,
        val pathGuard: Boolean = true,
        val hotplugAtClick: Boolean = false,
        var onAfterWrite: ((String) -> Unit)? = null,
        private val identity: PeripheralIdentity? = PeripheralIdentity("AA:BB:CC:DD:EE:01", "obot HID"),
    ) : HidTransport {
        var state = LinkState.CONNECTED
        val sent = mutableListOf<String>()
        val clickModes = mutableListOf<String>()

        private fun mode(): String = when {
            usbMounted -> "usb_abs"
            bleAbsCapable && bleAbsActive && touchSubscribed -> "ble_abs"
            else -> "ble_rel"
        }

        override fun write(line: String): String {
            if (line.startsWith("hello")) return "ok hello"
            val id = line.substringBefore(' ')
            val wire = line.substringAfter(' ')
            sent.add(wire)
            val modeAndCommand = wire.removePrefix("in_mode ")
            val guarded = wire != modeAndCommand
            val command = if (guarded) modeAndCommand.substringAfter(' ') else wire
            if (command == "click" && hotplugAtClick) usbMounted = true
            if (guarded && mode() != modeAndCommand.substringBefore(' ')) {
                return "$id err pointer path changed"
            }
            val reply = when {
                command == "status" -> {
                    """$id ok {"mode":"${mode()}","usb":"${if (mode() == "usb_abs") "ok" else "asleep"}","ble":"${if (mode() == "usb_abs") "unavailable" else "ok"}","ble_abs":$bleAbsCapable,""" +
                        "\"path_guard\":$pathGuard,\"keyboard\":false}"
                }
                command == "click" -> {
                    clickModes.add(mode())
                    "$id ok"
                }
                command == "ble_mode abs" -> {
                    if (!bleAbsCapable) {
                        "$id err ble abs unsupported"
                    } else {
                        bleAbsActive = true
                        "$id ok"
                    }
                }
                command == "ble_mode rel" -> {
                    bleAbsActive = false
                    "$id ok"
                }
                command.startsWith("tap ") || command.startsWith("hold ") || command.startsWith("swipe ") -> {
                    if (!usbMounted && !(bleAbsCapable && bleAbsActive && touchSubscribed)) {
                        "$id err absolute commands require absolute mode"
                    } else {
                        "$id ok"
                    }
                }
                else -> "$id ok"
            }
            onAfterWrite?.invoke(wire)
            return reply
        }

        override fun state(): LinkState = state

        override fun peripheralIdentity(): PeripheralIdentity? = identity

        override fun close() {
            state = LinkState.DISCONNECTED
        }
    }

    @Test
    fun `ble_abs executes guarded in_mode tap hold and swipe without relative homing`() {
        val transport = FakeDualBleTransport(usbMounted = false, bleAbsCapable = true, bleAbsActive = true)
        val client = BleHidClient(transport, maxPending = 8).apply { connect() }
        val store = InMemoryBlePointerPreferenceStore()
        var probeCalls = 0
        val executor = PointerExecutor(
            client = client,
            sleeper = {},
            preferenceStore = store,
            deviceKey = "meizu-20@aa:bb",
            bleAbsProbe = BleAbsProbe {
                probeCalls++
                true
            },
            systemBleHidReadyProvider = { true },
        )

        executor.tap(500, 250)
        executor.longPress(250, 500, 600)
        executor.swipe(100, 200, 900, 200, 350)

        assertEquals(1, probeCalls)
        assertEquals(BleAbsProbeOutcome.SUPPORTED, store.loadDeviceProbe("meizu-20@aa:bb"))
        assertTrue(transport.sent.contains("in_mode ble_abs tap 16384 8192"))
        assertTrue(transport.sent.contains("in_mode ble_abs hold 8192 16384 600"))
        assertTrue(transport.sent.contains("in_mode ble_abs swipe 3277 6553 29490 6553 350"))
        assertFalse(transport.sent.any { it.contains("move ") || it.endsWith(" home") })
    }

    @Test
    fun `failed ble_abs probe auto falls back to ble_rel with firmware home and persists device preference`() {
        val transport = FakeDualBleTransport(usbMounted = false, bleAbsCapable = true, bleAbsActive = true)
        val client = BleHidClient(transport, maxPending = 8).apply { connect() }
        val store = InMemoryBlePointerPreferenceStore()
        var probeCalls = 0
        val executor = PointerExecutor(
            client = client,
            sleeper = {},
            preferenceStore = store,
            deviceKey = "incompatible-rom@aa:bb",
            bleAbsProbe = BleAbsProbe {
                probeCalls++
                false
            },
            systemBleHidReadyProvider = { true },
        )

        executor.tap(500, 500)

        assertEquals(1, probeCalls)
        assertEquals(BleAbsProbeOutcome.UNSUPPORTED, store.loadDeviceProbe("incompatible-rom@aa:bb"))
        assertFalse(transport.bleAbsActive)
        assertTrue(transport.sent.contains("ble_mode rel"))
        assertTrue(transport.sent.contains("in_mode ble_rel home"))
        assertEquals("in_mode ble_rel click", transport.sent.last())
        assertFalse(transport.sent.any { it.contains("tap ") })

        transport.sent.clear()
        val nextExecutor = PointerExecutor(
            client = client,
            sleeper = {},
            preferenceStore = store,
            deviceKey = "incompatible-rom@aa:bb",
            bleAbsProbe = BleAbsProbe {
                probeCalls++
                true
            },
            systemBleHidReadyProvider = { true },
        )
        nextExecutor.tap(400, 400)
        assertEquals(1, probeCalls)
        assertEquals("in_mode ble_rel click", transport.sent.last())
        assertFalse(transport.sent.any { it.contains("tap ") })
    }

    @Test
    fun `missing touch subscription stays guarded ble_rel even when enumeration probe succeeds`() {
        val transport = FakeDualBleTransport(touchSubscribed = false)
        val client = BleHidClient(transport, maxPending = 8).apply { connect() }
        val store = InMemoryBlePointerPreferenceStore()
        val executor = PointerExecutor(
            client = client,
            sleeper = {},
            preferenceStore = store,
            deviceKey = "touch-not-ready",
            bleAbsProbe = BleAbsProbe { true },
            systemBleHidReadyProvider = { true },
        )

        executor.tap(500, 500)

        assertEquals("in_mode ble_rel click", transport.sent.last())
        assertFalse(transport.sent.any { it.contains("tap ") })
        assertEquals(BleAbsProbeOutcome.UNKNOWN, store.loadDeviceProbe("touch-not-ready"))
    }

    @Test
    fun `cached relative mode reuses firmware-homed calibration until route changes`() {
        val transport = FakeDualBleTransport(bleAbsActive = false)
        val client = BleHidClient(transport, maxPending = 8).apply { connect() }
        val store = InMemoryBlePointerPreferenceStore()
        store.savePolicy(BlePointerPolicy.FORCE_REL)
        val executor = PointerExecutor(client = client, sleeper = {}, preferenceStore = store, systemBleHidReadyProvider = { true })
        executor.tap(500, 500)
        assertTrue(transport.sent.contains("in_mode ble_rel home"))
        transport.sent.clear()

        executor.tap(510, 510)

        assertEquals("in_mode ble_rel click", transport.sent.last())
        assertFalse(transport.sent.contains("in_mode ble_rel home"))
    }

    @Test
    fun `hotplug before relative click rejects the old gesture without clicking USB`() {
        val transport = FakeDualBleTransport(
            bleAbsActive = false,
            pathGuard = true,
            hotplugAtClick = true,
        )
        val client = BleHidClient(transport).apply { connect() }
        val store = InMemoryBlePointerPreferenceStore()
        store.savePolicy(BlePointerPolicy.FORCE_REL)
        val executor = PointerExecutor(client = client, sleeper = {}, preferenceStore = store, systemBleHidReadyProvider = { true })

        val error = runCatching { executor.tap(500, 500) }.exceptionOrNull()

        assertTrue(error?.message?.contains("pointer path changed") == true)
        assertTrue(transport.sent.contains("in_mode ble_rel click"))
        assertTrue(transport.clickModes.isEmpty())
    }

    @Test
    fun `emergency between relative steps aborts the still running guarded gesture`() {
        val transport = FakeDualBleTransport(bleAbsActive = false)
        val client = BleHidClient(transport).apply { connect() }
        var stopped = false
        transport.onAfterWrite = { wire ->
            if (!stopped && wire.startsWith("in_mode ble_rel move ")) {
                stopped = true
                client.emergencyStop()
            }
        }
        val executor = PointerExecutor(client = client, sleeper = {}, systemBleHidReadyProvider = { true })

        val error = runCatching { executor.tap(500, 500) }.exceptionOrNull()

        assertTrue(error?.message?.contains("停止") == true)
        assertTrue(transport.sent.contains("reset"))
        assertTrue(transport.clickModes.isEmpty())
        assertTrue(transport.sent.contains("in_mode ble_rel home"))
        assertEquals(1, transport.sent.count { it.startsWith("in_mode ble_rel move ") })
    }

    @Test
    fun `manual policy overrides force relative or force absolute cleanly with path guard`() {
        val transport = FakeDualBleTransport(usbMounted = false, bleAbsCapable = true, bleAbsActive = true)
        val client = BleHidClient(transport, maxPending = 8).apply { connect() }
        val store = InMemoryBlePointerPreferenceStore()
        store.saveDeviceProbe("meizu-20", BleAbsProbeOutcome.SUPPORTED)
        store.savePolicy(BlePointerPolicy.FORCE_REL)

        val executor = PointerExecutor(
            client = client,
            sleeper = {},
            preferenceStore = store,
            deviceKey = "meizu-20",
            systemBleHidReadyProvider = { true },
        )
        executor.tap(500, 500)
        assertTrue(transport.sent.contains("ble_mode rel"))
        assertEquals("in_mode ble_rel click", transport.sent.last())
        assertFalse(transport.sent.any { it.contains("tap ") })

        transport.sent.clear()
        store.saveDeviceProbe("meizu-20", BleAbsProbeOutcome.UNSUPPORTED)
        store.savePolicy(BlePointerPolicy.FORCE_ABS)
        executor.tap(500, 250)
        assertTrue(transport.sent.contains("ble_mode abs"))
        assertEquals("in_mode ble_abs tap 16384 8192", transport.sent.last())
    }

    @Test
    fun `force absolute aborts cleanly when firmware lacks ble_abs capability`() {
        val transport = FakeDualBleTransport(usbMounted = false, bleAbsCapable = false, bleAbsActive = false)
        val client = BleHidClient(transport, maxPending = 8).apply { connect() }
        val store = InMemoryBlePointerPreferenceStore()
        store.savePolicy(BlePointerPolicy.FORCE_ABS)

        val executor = PointerExecutor(
            client = client,
            sleeper = {},
            preferenceStore = store,
            deviceKey = "legacy-board",
            systemBleHidReadyProvider = { true },
        )
        try {
            executor.tap(500, 500)
            fail("不支持蓝牙绝对触控的固件在强制绝对模式应中止，不得盲点")
        } catch (e: ExecutorAborted) {
            assertTrue(e.message!!.contains("绝对"))
        }
        assertFalse(transport.sent.any { it.contains("tap ") || it.contains("click") })
    }

    @Test
    fun `runtime transitions across usb_abs ble_abs and ble_rel rehome via firmware home cleanly`() {
        val transport = FakeDualBleTransport(usbMounted = true, bleAbsCapable = true, bleAbsActive = true)
        val client = BleHidClient(transport, maxPending = 8).apply { connect() }
        val store = InMemoryBlePointerPreferenceStore()
        val executor = PointerExecutor(
            client = client,
            sleeper = {},
            preferenceStore = store,
            deviceKey = "meizu-20",
            bleAbsProbe = BleAbsProbe { true },
            systemBleHidReadyProvider = { true },
        )

        executor.tap(500, 500)
        assertEquals("in_mode usb_abs tap 16384 16384", transport.sent.last())

        transport.sent.clear()
        transport.usbMounted = false
        executor.tap(250, 500)
        assertEquals("in_mode ble_abs tap 8192 16384", transport.sent.last())
        assertFalse(transport.sent.any { it.contains("move ") || it.endsWith(" home") })

        transport.sent.clear()
        store.savePolicy(BlePointerPolicy.FORCE_REL)
        executor.tap(500, 500)
        assertTrue(transport.sent.contains("ble_mode rel"))
        assertEquals(1, transport.sent.count { it == "in_mode ble_rel home" })
        assertEquals("in_mode ble_rel click", transport.sent.last())

        transport.sent.clear()
        transport.usbMounted = true
        executor.tap(750, 250)
        assertEquals("in_mode usb_abs tap 24575 8192", transport.sent.last())
        assertFalse(transport.sent.any { it.contains("move ") || it.endsWith(" home") })

        transport.sent.clear()
        transport.usbMounted = false
        executor.tap(500, 500)
        assertEquals(1, transport.sent.count { it == "in_mode ble_rel home" })
        assertEquals("in_mode ble_rel click", transport.sent.last())
    }

    @Test
    fun `AndroidBleAbsProbe accepts composite single board and fails closed on unrelated or multi-board ambiguity`() {
        val namedTransport = FakeDualBleTransport(
            usbMounted = false,
            bleAbsCapable = true,
            bleAbsActive = true,
            identity = PeripheralIdentity("AA:BB:CC:DD:EE:01", "obot 设备"),
        )
        val namedClient = BleHidClient(namedTransport, maxPending = 8).apply { connect() }

        // Real AOSP composite board: one touchscreen child + one Consumer Control / mouse child with SHA-1 descriptors
        val compositeBoardDevices = listOf(
            InputDeviceSnapshot(
                "obot 设备",
                "a1b2c3d4e5f60718293a4b5c6d7e8f9012345678",
                isVirtual = false,
                isExternal = true,
                hasDirectTouchscreen = true,
            ),
            InputDeviceSnapshot(
                "obot 设备 Consumer Control",
                "f0e1d2c3b4a5968778695a4b3c2d1e0f98765432",
                isVirtual = false,
                isExternal = true,
                hasDirectTouchscreen = false,
            ),
            InputDeviceSnapshot(
                "Other External Touch",
                "0000000000000000000000000000000000000001",
                isVirtual = false,
                isExternal = true,
                hasDirectTouchscreen = true,
            ),
        )
        val compositeProbe = AndroidBleAbsProbe(inputDevicesProvider = { compositeBoardDevices })
        assertTrue(compositeProbe.verifyBleAbs(namedClient))

        // Even when BluetoothDevice.getName() returns null, fallback prefix must NOT collide with Consumer Control child
        val unnamedTransport = FakeDualBleTransport(
            usbMounted = false,
            bleAbsCapable = true,
            bleAbsActive = true,
            identity = PeripheralIdentity("AA:BB:CC:DD:EE:01", null),
        )
        val unnamedClient = BleHidClient(unnamedTransport, maxPending = 8).apply { connect() }
        assertTrue(compositeProbe.verifyBleAbs(unnamedClient))

        // Unrelated external touchscreen must NOT fool the probe for our connected board
        val unrelatedOnlyProbe = AndroidBleAbsProbe(
            inputDevicesProvider = {
                listOf(InputDeviceSnapshot("Other External Touch", "1111", false, true, true))
            }
        )
        assertFalse(unrelatedOnlyProbe.verifyBleAbs(namedClient))

        // Two distinct external touchscreens with the same name -> SHA-1 descriptors cannot disambiguate -> fail-closed
        val twoBoardsProbe = AndroidBleAbsProbe(
            inputDevicesProvider = {
                listOf(
                    InputDeviceSnapshot("obot 设备", "sha1-board-a", false, true, true),
                    InputDeviceSnapshot("obot 设备", "sha1-board-b", false, true, true),
                )
            }
        )
        assertFalse(twoBoardsProbe.verifyBleAbs(namedClient))

        // Missing identity address, non-ble_abs firmware, or disconnected client all fail closed
        val blankAddrClient = BleHidClient(
            FakeDualBleTransport(identity = PeripheralIdentity("", "obot 设备")),
            maxPending = 8,
        ).apply { connect() }
        assertFalse(compositeProbe.verifyBleAbs(blankAddrClient))

        namedTransport.bleAbsCapable = false
        assertFalse(compositeProbe.verifyBleAbs(namedClient))
        namedTransport.bleAbsCapable = true
        namedClient.close()
        assertFalse(compositeProbe.verifyBleAbs(namedClient))
    }
}
