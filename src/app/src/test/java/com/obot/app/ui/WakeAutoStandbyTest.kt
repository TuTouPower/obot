package com.obot.app.ui

import android.content.Intent
import android.hardware.usb.UsbManager
import android.net.Uri
import android.nfc.NfcAdapter
import android.os.Looper
import android.widget.TextView
import com.obot.app.R
import com.obot.app.agent.HardStopController
import com.obot.app.agent.InMemorySecretStore
import com.obot.app.agent.LocalAgentRuntime
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.RunResult
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.agent.VoiceSourceMode
import com.obot.app.agent.testAgentConfig
import com.obot.app.bridge.HidMicState
import com.obot.app.service.ObotAccessibilityService
import com.obot.app.service.StopSharingReceiver
import com.obot.app.voice.PhoneMicCapture
import com.obot.app.voice.PhoneMicPermission
import com.obot.app.voice.PhoneMicResult
import com.obot.app.voice.StandaloneVoiceRuntime
import com.obot.app.voice.TtsEngine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class WakeAutoStandbyTest {
    private var service: ServiceController<ObotAccessibilityService>? = null

    @Before
    fun configureStandaloneAgent() {
        val store = InMemorySecretStore()
        MainActivity.secretStoreFactory = { store }
        LocalAgentStore(RuntimeEnvironment.getApplication(), store).saveConfig(testAgentConfig())
    }

    @After
    fun destroyService() {
        MainActivity.secretStoreFactory = null
        service?.destroy()
        idle()
    }

    @Test
    fun `wake intents auto-enter standby and hand the screen back`() {
        connectCaptureService()
        for (intent in wakeIntents()) {
            ObotAccessibilityService.instance?.stopSharing()
            idle()
            val activity = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
            idle()
            assertTrue("Wake must start standby for ${intent.action}", ObotAccessibilityService.state.value.sharing)
            assertTrue("Wake must return to background for ${intent.action}", activity.get().isFinishing)
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun `missing local model config keeps guidance on screen instead of returning to background`() {
        val emptySecrets = InMemorySecretStore()
        MainActivity.secretStoreFactory = { emptySecrets }
        LocalAgentStore(RuntimeEnvironment.getApplication(), emptySecrets)
            .saveConfig(com.obot.app.agent.testAgentConfig(vlmBaseUrl = "", vlmApiKey = "", vlmModel = ""))
        connectCaptureService()
        val activity = Robolectric.buildActivity(MainActivity::class.java, wakeIntents().first()).setup()
        idle()
        assertFalse(ObotAccessibilityService.state.value.sharing)
        assertFalse("Missing prerequisites must keep the guidance screen", activity.get().isFinishing)
        val status = activity.get().findViewById<TextView>(R.id.tvStatus).text.toString()
        assertTrue("Guidance must name the missing model config: $status", status.contains("模型"))
        activity.pause().stop().destroy()
    }

    @Test
    fun `wake before service binds shows recovery guidance`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java, wakeIntents().first()).setup()
        idle()
        assertFalse(ObotAccessibilityService.state.value.sharing)
        assertFalse(activity.get().isFinishing)
        val status = activity.get().findViewById<TextView>(R.id.tvStatus).text.toString()
        assertTrue("Guidance must name the service recovery: $status", status.contains("服务"))
        activity.pause().stop().destroy()
    }

    @Test
    fun `stop standby followed by a physical wake re-enters standby`() {
        connectCaptureService()
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        ObotAccessibilityService.instance?.startStandaloneStandby()
        idle()
        assertTrue(ObotAccessibilityService.state.value.sharing)
        ObotAccessibilityService.instance?.stopSharing("手动停止待命")
        idle()
        assertFalse(ObotAccessibilityService.state.value.sharing)

        activity.newIntent(wakeIntents().last())
        idle()
        assertTrue("A new physical wake must re-enter standby", ObotAccessibilityService.state.value.sharing)
        assertTrue(activity.get().isFinishing)
        activity.pause().stop().destroy()
    }

    @Test
    fun `wake before service binds enters standby once binding completes`() {
        shadowOf(RuntimeEnvironment.getApplication())
            .grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        val activity = Robolectric.buildActivity(MainActivity::class.java, wakeIntents().first()).setup()
        idle()
        assertFalse(ObotAccessibilityService.state.value.sharing)
        assertFalse(activity.get().isFinishing)

        connectCaptureService()
        idle()
        assertTrue("Standby must resume after the service binds", ObotAccessibilityService.state.value.sharing)
        assertTrue(activity.get().isFinishing)
        activity.pause().stop().destroy()
    }

    @Test
    fun `notification stop action tears down standby`() {
        connectCaptureService()
        val activity = Robolectric.buildActivity(MainActivity::class.java, wakeIntents().first()).setup()
        idle()
        assertTrue(ObotAccessibilityService.state.value.sharing)
        StopSharingReceiver().onReceive(RuntimeEnvironment.getApplication(), Intent())
        idle()
        assertFalse("Notification stop must end standby", ObotAccessibilityService.state.value.sharing)
        activity.pause().stop().destroy()
    }

    private class CountingPhoneMic : PhoneMicCapture {
        val calls = AtomicInteger(0)
        val firstCall = CountDownLatch(1)
        override fun capture(stop: HardStopController): PhoneMicResult {
            calls.incrementAndGet()
            firstCall.countDown()
            return PhoneMicResult.Success(ByteArray(6400))
        }
    }

    private fun installCountingRuntime(
        mic: CountingPhoneMic,
        mode: VoiceSourceMode,
        micState: HidMicState = HidMicState.ABSENT,
        writes: CopyOnWriteArrayList<Byte>? = null,
    ) {
        val runtime = StandaloneVoiceRuntime(
            context = RuntimeEnvironment.getApplication(),
            transportProvider = { null },
            runGoal = { RunResult(LocalAgentRuntime.STATUS_FINISHED, 1) },
            onHardStop = {},
            ttsEngine = object : TtsEngine {
                override fun speak(text: String, onDone: () -> Unit, onError: (String) -> Unit) = onDone()
                override fun stop() = Unit
                override fun chineseOfflineAvailable(): Boolean = true
            },
            writeVoiceControl = { cmd ->
                writes?.add(cmd)
                true
            },
            phoneMic = mic,
            phoneMicPermission = object : PhoneMicPermission {
                override fun isGranted(): Boolean = true
                override fun request(): Boolean = true
            },
            sourceMode = { mode },
            peripheralMicState = { micState },
            peripheralConnected = { true },
        )
        StandaloneAgentHost.installTestVoiceRuntime(runtime)
    }

    @Test
    fun `nfc wake with forced phone mic opens detached phone capture`() {
        val app = RuntimeEnvironment.getApplication()
        val store = InMemorySecretStore()
        MainActivity.secretStoreFactory = { store }
        LocalAgentStore(app, store).saveConfig(
            testAgentConfig().copy(voiceSourceMode = VoiceSourceMode.PHONE),
        )
        StandaloneAgentHost.resetForTest()
        val mic = CountingPhoneMic()
        installCountingRuntime(mic, VoiceSourceMode.PHONE)
        try {
            connectCaptureService()
            val nfcIntent = Intent(NfcAdapter.ACTION_NDEF_DISCOVERED, Uri.parse("obot://wake"))
            val activity = Robolectric.buildActivity(MainActivity::class.java, nfcIntent).setup()
            idle()
            assertTrue("NFC 强制手机麦须触发 detached 手机麦采集", mic.firstCall.await(3, TimeUnit.SECONDS))
            assertTrue("NFC 唤醒仍须进入待命", ObotAccessibilityService.state.value.sharing)
            activity.pause().stop().destroy()
        } finally {
            StandaloneAgentHost.resetForTest()
        }
    }

    @Test
    fun `nfc wake in auto mode without peripheral does not open phone capture`() {
        StandaloneAgentHost.resetForTest()
        val mic = CountingPhoneMic()
        installCountingRuntime(mic, VoiceSourceMode.AUTO)
        try {
            connectCaptureService()
            val nfcIntent = Intent(NfcAdapter.ACTION_NDEF_DISCOVERED, Uri.parse("obot://wake"))
            val activity = Robolectric.buildActivity(MainActivity::class.java, nfcIntent).setup()
            idle()
            Thread.sleep(600)
            idle()
            assertEquals("自动模式无外设时 NFC 不得抢弹手机麦", 0, mic.calls.get())
            assertTrue("NFC 唤醒仍须进入待命", ObotAccessibilityService.state.value.sharing)
            activity.pause().stop().destroy()
        } finally {
            StandaloneAgentHost.resetForTest()
        }
    }

    @Test
    fun `nfc wake with connected peripheral opens board listen without phone capture`() {
        StandaloneAgentHost.resetForTest()
        val mic = CountingPhoneMic()
        val writes = CopyOnWriteArrayList<Byte>()
        installCountingRuntime(mic, VoiceSourceMode.AUTO, micState = HidMicState.READY, writes = writes)
        val fakeClient = com.obot.app.bridge.BleHidClient(
            object : com.obot.app.bridge.HidTransport {
                override fun write(line: String): String = "ok hello"
                override fun state(): com.obot.app.bridge.LinkState = com.obot.app.bridge.LinkState.CONNECTED
                override fun close() = Unit
            },
        ).apply { connect() }
        StandaloneAgentHost.installTestPeripheral(
            client = fakeClient,
            snapshot = com.obot.app.agent.PeripheralStatusSnapshot(
                connected = true,
                micState = HidMicState.READY,
            ),
        )
        try {
            connectCaptureService()
            val nfcIntent = Intent(NfcAdapter.ACTION_NDEF_DISCOVERED, Uri.parse("obot://wake"))
            val activity = Robolectric.buildActivity(MainActivity::class.java, nfcIntent).setup()
            idle()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!writes.contains(com.obot.app.bridge.BleVoiceGatt.CMD_LISTEN) && System.nanoTime() < deadline) {
                idle()
                Thread.sleep(10)
            }
            assertTrue(
                "NFC 已连接外设须走板载免唤醒续听字节: $writes",
                writes.contains(com.obot.app.bridge.BleVoiceGatt.CMD_LISTEN),
            )
            assertEquals("板载麦就绪时不得调用手机麦", 0, mic.calls.get())
            assertTrue("NFC 唤醒仍须进入待命", ObotAccessibilityService.state.value.sharing)
            activity.pause().stop().destroy()
        } finally {
            StandaloneAgentHost.resetForTest()
        }
    }

    private fun connectCaptureService() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        service = controller
        ReflectionHelpers.callInstanceMethod<Void>(controller.get(), "onServiceConnected")
        idle()
        assertTrue("Capture service is connected", ObotAccessibilityService.state.value.connected)
    }

    private fun wakeIntents() = listOf(
        Intent(Intent.ACTION_VIEW, Uri.parse("obot://wake")),
        Intent(NfcAdapter.ACTION_NDEF_DISCOVERED, Uri.parse("obot://wake")),
        Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED)
    )

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
}
