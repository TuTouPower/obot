package com.obot.app.ui

import com.obot.app.agent.testAgentConfig
import android.os.Looper
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import com.obot.app.R
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.AgentScopeMode
import com.obot.app.agent.AgentStopHub
import com.obot.app.agent.LocalAgentRuntime
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.RunResult
import com.obot.app.agent.SecretStore
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.bridge.BleHidClient
import com.obot.app.bridge.BleVoiceGatt
import com.obot.app.bridge.HidTransport
import com.obot.app.bridge.LinkState
import com.obot.app.voice.StandaloneVoiceRuntime
import com.obot.app.voice.TtsEngine
import com.obot.app.voice.VoiceDialogState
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
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class VoiceScopeSettingsUiTest {
    private class MemorySecrets : SecretStore {
        val data = mutableMapOf<String, String>()
        override fun read(key: String): String? = data[key]
        override fun write(key: String, value: String) { data[key] = value }
    }

    private class FakeTts : TtsEngine {
        val spoken = CopyOnWriteArrayList<String>()
        var stopped = false
        private var lastDone: (() -> Unit)? = null
        override fun speak(text: String, onDone: () -> Unit, onError: (String) -> Unit) {
            spoken += text
            lastDone = onDone
        }
        override fun stop() {
            stopped = true
            lastDone = null
        }
        override fun chineseOfflineAvailable(): Boolean = true
        fun finishLast() {
            val cb = lastDone
            lastDone = null
            cb?.invoke()
        }
    }

    @Before
    fun setUp() {
        StandaloneAgentHost.resetForTest()
    }

    @After
    fun tearDown() {
        AgentSettingsActivity.secretStoreFactory = null
        StandaloneAgentHost.resetForTest()
    }

    @Test
    fun `settings exposes daily defaults and reloads the committed dev-test and speech preferences`() {
        val secrets = MemorySecrets()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        LocalAgentStore(RuntimeEnvironment.getApplication(), secrets).saveConfig(testAgentConfig())

        val first = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val act1 = first.get()
        shadowOf(Looper.getMainLooper()).idle()

        val rgScope = act1.findViewById<RadioGroup>(R.id.rgScopeMode)
        val cbSteps = act1.findViewById<CheckBox>(R.id.cbAnnounceSteps)
        val etCaptureShortSide = act1.findViewById<EditText>(R.id.etCaptureShortSide)
        assertEquals(R.id.rbScopeDaily, rgScope.checkedRadioButtonId)
        assertFalse("执行步骤语音提示默认必须关闭静音", cbSteps.isChecked)
        assertEquals("720", etCaptureShortSide.text.toString())

        // 使用真实点击交互切换为开发测试模式 + 开启步骤语音提示 + 紧凑截图短边并保存
        act1.findViewById<RadioButton>(R.id.rbScopeDevTest).performClick()
        cbSteps.performClick()
        etCaptureShortSide.setText("540")
        val save = act1.findViewById<Button>(R.id.btnSaveConfig)
        save.performClick()
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
        while (!save.isEnabled && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("保存应完成", save.isEnabled)
        val reloaded = LocalAgentStore(RuntimeEnvironment.getApplication(), secrets).loadConfig()
        assertEquals(AgentScopeMode.DEV_TEST, reloaded.scopeMode)
        assertTrue(reloaded.announceSteps)
        assertEquals(540, reloaded.captureMaxShortSide)
        first.pause().stop().destroy()

        // 重新打开设置页，忠实回显已保存的模式、步骤语音开关与短边配置，并验证非法溢出与清空重置交互
        val second = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val act2 = second.get()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(R.id.rbScopeDevTest, act2.findViewById<RadioGroup>(R.id.rgScopeMode).checkedRadioButtonId)
        assertTrue(act2.findViewById<CheckBox>(R.id.cbAnnounceSteps).isChecked)
        val etShort2 = act2.findViewById<EditText>(R.id.etCaptureShortSide)
        assertEquals("540", etShort2.text.toString())

        // 输入 Int 溢出整数时必须显示范围错误并阻止保存（保留原先的 540）
        etShort2.setText("999999999999")
        act2.findViewById<Button>(R.id.btnSaveConfig).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(act2.findViewById<android.widget.TextView>(R.id.tvConfigStatus).text.toString().contains("480..1080"))
        assertEquals(540, LocalAgentStore(RuntimeEnvironment.getApplication(), secrets).loadConfig().captureMaxShortSide)

        // 清空输入框点击保存时恢复默认 720 并同步回显到输入框
        etShort2.setText("")
        val save2 = act2.findViewById<Button>(R.id.btnSaveConfig)
        save2.performClick()
        val d2 = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
        while (!save2.isEnabled && System.nanoTime() < d2) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertEquals("720", etShort2.text.toString())
        assertEquals(720, LocalAgentStore(RuntimeEnvironment.getApplication(), secrets).loadConfig().captureMaxShortSide)
        second.pause().stop().destroy()
    }

    @Test
    fun `StandaloneAgentHost hardStop cancels active SPEAKING_QUESTION voice state and triggers HID reset`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = MemorySecrets()
        val store = LocalAgentStore(app, secrets)
        store.saveConfig(
            testAgentConfig(
                vlmBaseUrl = "https://vlm.example.com",
                vlmApiKey = "k",
                vlmModel = "m",
                scopeMode = AgentScopeMode.DEV_TEST,
                announceSteps = false,
            )
        )
        val resetLatch = CountDownLatch(1)
        val transport = object : HidTransport {
            override fun write(line: String): String {
                if (line.startsWith("hello")) return "ok hello"
                val id = line.substringBefore(' ')
                if (line.endsWith(" reset")) resetLatch.countDown()
                return "$id ok"
            }
            override fun writeEmergency(line: String): String = write(line)
            override fun state(): LinkState = LinkState.CONNECTED
            override fun close() = Unit
        }
        val client = BleHidClient(transport).apply { connect() }
        StandaloneAgentHost.ensureInitialized()
        StandaloneAgentHost.installTestPeripheral(client)

        val fakeTts = FakeTts()
        val voice = StandaloneVoiceRuntime(
            context = app,
            transportProvider = { null },
            runGoal = { RunResult(LocalAgentRuntime.STATUS_FINISHED, 1) },
            onHardStop = { StandaloneAgentHost.hardStop() },
            ttsEngine = fakeTts,
        )
        StandaloneAgentHost.installTestVoiceRuntime(voice)
        // 先令语音状态机真实进入 SPEAKING_QUESTION 非空闲态
        voice.onGoalFinished("填表任务", RunResult(LocalAgentRuntime.STATUS_ASK_USER, 1, reply = "请确认提交？"))
        assertEquals(VoiceDialogState.SPEAKING_QUESTION, voice.coordinator.state)
        assertEquals(listOf("请确认提交？"), fakeTts.spoken.toList())

        // 仅触发生产 StandaloneAgentHost.hardStop()：应自动取消非空闲语音态、停止 TTS 且外设收到 reset
        StandaloneAgentHost.hardStop()
        assertEquals(VoiceDialogState.IDLE, voice.coordinator.state)
        assertTrue("急停必须停止正在播报的离线 TTS", fakeTts.stopped)
        assertTrue(AgentStopHub.controller().isStopped())
        assertTrue("生产急停必须下发外设 reset", resetLatch.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun `StandaloneVoiceRuntime serializes mute unmute listen BLE control bytes in strict FIFO order`() {
        val app = RuntimeEnvironment.getApplication()
        val fakeTts = FakeTts()
        val writtenBytes = CopyOnWriteArrayList<Byte>()
        val listenWritten = CountDownLatch(1)
        val voice = StandaloneVoiceRuntime(
            context = app,
            transportProvider = { null },
            runGoal = { RunResult(LocalAgentRuntime.STATUS_FINISHED, 1) },
            onHardStop = {},
            ttsEngine = fakeTts,
            writeVoiceControl = { cmd ->
                // 刻意拉长 'm' 与 'u' 的写入耗时，验证单线程 bleControlExecutor 仍严格保持 'm' -> 'u' -> 'l' FIFO
                if (cmd == BleVoiceGatt.CMD_MUTE || cmd == BleVoiceGatt.CMD_UNMUTE) {
                    Thread.sleep(25)
                }
                writtenBytes += cmd
                if (cmd == BleVoiceGatt.CMD_LISTEN) {
                    listenWritten.countDown()
                }
                true
            },
            tailGuardMs = 20L,
        )
        try {
            voice.onGoalFinished("发送消息", RunResult(LocalAgentRuntime.STATUS_ASK_USER, 1, reply = "发给哪位联系人？"))
            assertEquals(VoiceDialogState.SPEAKING_QUESTION, voice.coordinator.state)
            fakeTts.finishLast()

            assertTrue("尾音窗后应按序下发 'l' 开启续听", listenWritten.await(2, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (voice.coordinator.state != VoiceDialogState.AWAITING_FOLLOW_UP && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(VoiceDialogState.AWAITING_FOLLOW_UP, voice.coordinator.state)
            assertEquals(
                listOf(BleVoiceGatt.CMD_MUTE, BleVoiceGatt.CMD_UNMUTE, BleVoiceGatt.CMD_LISTEN),
                writtenBytes.toList(),
            )
        } finally {
            voice.shutdown()
        }
    }
}
