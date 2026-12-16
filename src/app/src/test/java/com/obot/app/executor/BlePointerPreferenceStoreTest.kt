package com.obot.app.executor

import android.content.Context
import android.view.LayoutInflater
import android.widget.RadioGroup
import com.obot.app.R
import com.obot.app.ui.bindBlePointerPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class BlePointerPreferenceStoreTest {

    @Test
    fun `policy and per-device probe results survive SharedPreferences reload`() {
        val context = RuntimeEnvironment.getApplication()
        val secrets = com.obot.app.agent.InMemorySecretStore()
        val store = SharedPrefsBlePointerPreferenceStore(context) {
            com.obot.app.agent.LocalAgentStore(context, secrets)
        }
        assertEquals(BlePointerPolicy.AUTO, store.loadPolicy())
        assertEquals(BleAbsProbeOutcome.UNKNOWN, store.loadDeviceProbe("dev-a"))

        store.savePolicy(BlePointerPolicy.FORCE_REL)
        store.saveDeviceProbe("dev-a", BleAbsProbeOutcome.UNSUPPORTED)
        store.saveDeviceProbe("dev-b", BleAbsProbeOutcome.SUPPORTED)

        val reloaded = SharedPrefsBlePointerPreferenceStore(context) {
            com.obot.app.agent.LocalAgentStore(context, secrets)
        }
        assertEquals(BlePointerPolicy.FORCE_REL, reloaded.loadPolicy())
        assertEquals(BleAbsProbeOutcome.UNSUPPORTED, reloaded.loadDeviceProbe("dev-a"))
        assertEquals(BleAbsProbeOutcome.SUPPORTED, reloaded.loadDeviceProbe("dev-b"))

        reloaded.clearDeviceProbe("dev-a")
        assertEquals(BleAbsProbeOutcome.UNKNOWN, reloaded.loadDeviceProbe("dev-a"))
        assertEquals(BleAbsProbeOutcome.SUPPORTED, reloaded.loadDeviceProbe("dev-b"))
    }

    @Test
    fun `legacy probe cache is invalidated once on upgrade`() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("ble_pointer_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("probe_legacy-a", "unsupported")
            .putString("probe_legacy-b", "supported")
            .remove("probe_schema_version")
            .commit()

        val store = SharedPrefsBlePointerPreferenceStore(context)
        assertEquals(BleAbsProbeOutcome.UNKNOWN, store.loadDeviceProbe("legacy-a"))
        assertEquals(BleAbsProbeOutcome.UNKNOWN, store.loadDeviceProbe("legacy-b"))

        store.saveDeviceProbe("legacy-a", BleAbsProbeOutcome.SUPPORTED)
        val reopened = SharedPrefsBlePointerPreferenceStore(context)
        assertEquals(BleAbsProbeOutcome.SUPPORTED, reopened.loadDeviceProbe("legacy-a"))
    }

    @Test
    fun `settings radio group persists manual bluetooth pointer policy and clears probe on auto`() {
        val context = RuntimeEnvironment.getApplication()
        context.setTheme(R.style.Theme_Obot)
        val secrets = com.obot.app.agent.InMemorySecretStore()
        val store = SharedPrefsBlePointerPreferenceStore(context) {
            com.obot.app.agent.LocalAgentStore(context, secrets)
        }
        val deviceKey = SharedPrefsBlePointerPreferenceStore.currentDeviceKey()
        store.saveDeviceProbe(deviceKey, BleAbsProbeOutcome.UNSUPPORTED)

        val root = LayoutInflater.from(context).inflate(R.layout.activity_agent_settings, null)
        val group = root.findViewById<RadioGroup>(R.id.rgBlePointerPolicy)
        val observed = mutableListOf<BlePointerPolicy>()
        bindBlePointerPolicy(group, store, deviceKey) { observed.add(it) }
        assertEquals(R.id.rbBlePointerAuto, group.checkedRadioButtonId)

        group.check(R.id.rbBlePointerRel)
        assertEquals(BlePointerPolicy.FORCE_REL, store.loadPolicy())

        group.check(R.id.rbBlePointerAbs)
        assertEquals(BlePointerPolicy.FORCE_ABS, store.loadPolicy())

        group.check(R.id.rbBlePointerAuto)
        assertEquals(BlePointerPolicy.AUTO, store.loadPolicy())
        assertEquals(BleAbsProbeOutcome.UNKNOWN, store.loadDeviceProbe(deviceKey))
        assertEquals(
            listOf(BlePointerPolicy.FORCE_REL, BlePointerPolicy.FORCE_ABS, BlePointerPolicy.AUTO),
            observed,
        )
    }

    @Test
    fun `currentDeviceKey isolates probe outcomes per peripheral MAC and clearAllDeviceProbes resets all`() {
        val context = RuntimeEnvironment.getApplication()
        val secrets = com.obot.app.agent.InMemorySecretStore()
        val store = SharedPrefsBlePointerPreferenceStore(context) {
            com.obot.app.agent.LocalAgentStore(context, secrets)
        }
        val boardA = SharedPrefsBlePointerPreferenceStore.currentDeviceKey("AA:BB:CC:DD:EE:01")
        val boardB = SharedPrefsBlePointerPreferenceStore.currentDeviceKey("AA:BB:CC:DD:EE:02")
        assertTrue(boardA != boardB)

        store.saveDeviceProbe(boardA, BleAbsProbeOutcome.SUPPORTED)
        store.saveDeviceProbe(boardB, BleAbsProbeOutcome.UNSUPPORTED)
        assertEquals(BleAbsProbeOutcome.SUPPORTED, store.loadDeviceProbe(boardA))
        assertEquals(BleAbsProbeOutcome.UNSUPPORTED, store.loadDeviceProbe(boardB))

        store.clearAllDeviceProbes()
        assertEquals(BleAbsProbeOutcome.UNKNOWN, store.loadDeviceProbe(boardA))
        assertEquals(BleAbsProbeOutcome.UNKNOWN, store.loadDeviceProbe(boardB))
    }
}
