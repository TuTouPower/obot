package com.obot.app.ui

import com.obot.app.agent.testAgentConfig
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import com.obot.app.R
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.LocalAgentRuntime
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.PeripheralStatusSnapshot
import com.obot.app.agent.SecretStore
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.bridge.BleHidClient
import com.obot.app.bridge.BundledFirmwareManifestParser
import com.obot.app.bridge.BundledFirmwareSource
import com.obot.app.bridge.HidLinkException
import com.obot.app.bridge.HidMode
import com.obot.app.bridge.HidTransport
import com.obot.app.bridge.LinkState
import com.obot.app.bridge.OtaTransport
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
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class OtaSettingsUiTest {
    private class MemorySecrets : SecretStore {
        val data = mutableMapOf<String, String>()
        override fun read(key: String): String? = data[key]
        override fun write(key: String, value: String) { data[key] = value }
    }

    private fun makeEsp32S3Binary(
        size: Int = 2048,
        version: String = "0.4.1",
        profile: String = "voice_16m",
    ): ByteArray {
        val bytes = ByteArray(size) { 0x5A }
        bytes[0] = 0xE9.toByte()
        bytes[1] = 6
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(12, 0x0009)
            putInt(32, 0xABCD5432.toInt())
        }
        val meta = "OBOT_FW_META:ver=$version;profile=$profile;".toByteArray(Charsets.UTF_8)
        System.arraycopy(meta, 0, bytes, 160, meta.size)
        return bytes
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Before
    fun setUp() {
        ReadinessCollector.offlineAsrStatusOverride = com.obot.app.voice.AsrAssetStatus(true)
        StandaloneAgentHost.resetForTest()
    }

    @After
    fun tearDown() {
        ReadinessCollector.offlineAsrStatusOverride = null
        AgentSettingsActivity.secretStoreFactory = null
        StandaloneAgentHost.resetForTest()
    }

    @Test
    fun `settings displays firmware version rollback state rejects bad package and completes OTA upgrade`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = MemorySecrets()
        AgentSettingsActivity.secretStoreFactory = { secrets }

        val fakeTransport = object : HidTransport {
            override fun write(line: String): String =
                if (line.startsWith("hello")) "ok hello" else "${line.substringBefore(' ')} ok"
            override fun state(): LinkState = LinkState.CONNECTED
            override fun close() = Unit
        }
        val fakeClient = BleHidClient(fakeTransport).apply { connect() }
        StandaloneAgentHost.installTestPeripheral(
            client = fakeClient,
            snapshot = PeripheralStatusSnapshot(
                connected = true,
                linkSummary = "外设已连接（模式：ble_abs）",
                mode = HidMode.BLE_ABS,
                fwVersion = "0.4.0",
                otaSlot = "app0",
                otaState = "valid",
                otaRollbackDetected = true,
                otaLastInvalidSlot = "app1",
            ),
        )

        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        val fwInfo = activity.findViewById<TextView>(R.id.tvOtaFirmwareInfo)
        val pkgStatus = activity.findViewById<TextView>(R.id.tvOtaPackageStatus)
        val startBtn = activity.findViewById<Button>(R.id.btnStartOta)
        val progressBar = activity.findViewById<ProgressBar>(R.id.pbOtaProgress)
        val progressText = activity.findViewById<TextView>(R.id.tvOtaProgress)

        assertTrue(fwInfo.text.toString().contains("v0.4.0"))
        assertTrue(fwInfo.text.toString().contains("app0"))
        assertTrue(fwInfo.text.toString().contains("已自动回滚"))
        assertFalse(startBtn.isEnabled)

        val badFile = File(app.cacheDir, "bad_ota.bin").apply { writeBytes(ByteArray(300)) }
        activity.importOtaFirmware(Uri.fromFile(badFile))
        val badDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!pkgStatus.text.toString().contains("校验未通过") && System.nanoTime() < badDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(pkgStatus.text.toString().contains("校验未通过"))
        assertFalse(startBtn.isEnabled)

        val goodBytes = makeEsp32S3Binary(2048, version = "0.4.1")
        val goodSha = sha256Hex(goodBytes)
        val goodFile = File(app.cacheDir, "hid_bridge.ino.bin").apply { writeBytes(goodBytes) }
        activity.importOtaFirmware(Uri.fromFile(goodFile))
        val goodDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!startBtn.isEnabled && System.nanoTime() < goodDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(pkgStatus.text.toString().contains("0.4.1"))
        assertTrue(startBtn.isEnabled)

        val doneLatch = CountDownLatch(1)
        StandaloneAgentHost.installTestOtaTransport { _ ->
            object : OtaTransport {
                var reconnected = false
                var expectedTotal = 0
                var pending = 0
                var rxTotal = 0
                val acks = java.util.concurrent.LinkedBlockingQueue<String>()

                override fun isConnected(): Boolean = true
                override fun maxChunkPayloadBytes(): Int = 496
                override fun sendControl(command: String): String = when {
                    command == "ota_info" && !reconnected ->
                        """{"version":"0.4.0","board_profile":"voice_16m","slot":"app0","next_slot":"app1","state":"valid","max_bytes":3145728,"rollback_possible":false,"rollback_detected":false,"last_invalid":null,"running_sha256":""}"""
                    command == "ota_info" && reconnected ->
                        """{"version":"0.4.1","board_profile":"voice_16m","slot":"app1","next_slot":"app0","state":"valid","max_bytes":3145728,"rollback_possible":true,"rollback_detected":false,"last_invalid":null,"running_sha256":"$goodSha"}"""
                    command.startsWith("ota_begin ") -> {
                        expectedTotal = command.split(' ')[1].toInt()
                        """{"slot":"app1","chunk_max":496,"window_bytes":960}"""
                    }
                    command == "ota_end" -> """{"slot":"app1","reboot":true}"""
                    else -> "ok"
                }

                override fun writeDataChunk(packet: ByteArray, withResponse: Boolean) {
                    val payloadLen = packet.size - 4
                    rxTotal += payloadLen
                    pending += payloadLen
                    if (rxTotal == expectedTotal || pending >= 960 || withResponse) {
                        pending = 0
                        acks.offer("ack $rxTotal")
                    }
                }

                override fun flushAck(expectedTotal: Int, windowAckExpected: Boolean, timeoutMs: Long): String =
                    acks.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw HidLinkException("timeout")

                override fun waitRebootAndReconnect(timeoutMs: Long): Boolean {
                    reconnected = true
                    return true
                }
            }
        }
        startBtn.performClick()

        val otaDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < otaDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (progressText.text.toString().contains("升级成功")) {
                doneLatch.countDown()
                break
            }
            Thread.sleep(10)
        }
        assertEquals(0L, doneLatch.count)
        assertEquals(100, progressBar.progress)
        assertTrue(progressText.text.toString().contains("app1"))
        assertTrue(progressText.text.toString().contains("0.4.1"))
        controller.pause().stop().destroy()
    }

    @Test
    fun `StandaloneAgentHost blocks AI goal execution while OTA upgrade is running`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = MemorySecrets()
        val store = LocalAgentStore(app, secrets)
        store.saveConfig(
            testAgentConfig(
                vlmBaseUrl = "https://vlm.example.com",
                vlmApiKey = "k",
                vlmModel = "m",
            )
        )
        val otaEntered = CountDownLatch(1)
        val allowOtaFinish = CountDownLatch(1)
        val bytes = makeEsp32S3Binary(1024, version = "0.4.1")
        StandaloneAgentHost.installTestOtaTransport { _ ->
            object : OtaTransport {
                override fun isConnected(): Boolean = true
                override fun maxChunkPayloadBytes(): Int = 496
                override fun sendControl(command: String): String {
                    if (command == "ota_info") {
                        return """{"version":"0.4.0","board_profile":"voice_16m","slot":"app0","next_slot":"app1","state":"valid","max_bytes":3145728,"rollback_possible":false,"rollback_detected":false,"last_invalid":null,"running_sha256":""}"""
                    }
                    if (command.startsWith("ota_begin ")) {
                        otaEntered.countDown()
                        allowOtaFinish.await(3, TimeUnit.SECONDS)
                        throw HidLinkException("aborted")
                    }
                    return "ok"
                }
                override fun writeDataChunk(packet: ByteArray, withResponse: Boolean) = Unit
                override fun flushAck(expectedTotal: Int, windowAckExpected: Boolean, timeoutMs: Long): String = "ack $expectedTotal"
                override fun waitRebootAndReconnect(timeoutMs: Long): Boolean = false
            }
        }
        assertTrue(
            StandaloneAgentHost.selectOtaFirmware("fw.bin", java.io.ByteArrayInputStream(bytes)).isSuccess
        )
        StandaloneAgentHost.startOtaUpgrade(app)
        assertTrue(otaEntered.await(2, TimeUnit.SECONDS))
        try {
            val goalRes = StandaloneAgentHost.runManagedGoal(
                appContext = app,
                goal = "打开设置",
                store = store,
                onStatus = {},
                notifyVoiceFollowUp = false,
            )
            assertEquals(LocalAgentRuntime.STATUS_BLOCKED_EXECUTION, goalRes.status)
            assertTrue(goalRes.blockedReason.contains("无线升级"))
        } finally {
            allowOtaFinish.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (StandaloneAgentHost.otaState.value.active && System.nanoTime() < deadline) {
                Thread.sleep(5)
            }
        }
        assertFalse(StandaloneAgentHost.otaState.value.active)
    }

    @Test
    fun `UI abort button cancels OTA and Failed or RolledBack outcomes update UI text`() {
        val app = RuntimeEnvironment.getApplication()
        AgentSettingsActivity.secretStoreFactory = { MemorySecrets() }
        val fakeClient = BleHidClient(object : HidTransport {
            override fun write(line: String): String = "ok hello"
            override fun state(): LinkState = LinkState.CONNECTED
            override fun close() = Unit
        }).apply { connect() }
        StandaloneAgentHost.installTestPeripheral(
            client = fakeClient,
            snapshot = PeripheralStatusSnapshot(
                connected = true,
                fwVersion = "0.4.0",
                otaSlot = "app0",
                otaState = "valid",
            ),
        )
        val firstChunkWritten = CountDownLatch(1)
        val allowContinue = CountDownLatch(1)
        val sentCommands = java.util.Collections.synchronizedList(mutableListOf<String>())
        StandaloneAgentHost.installTestOtaTransport { _ ->
            object : OtaTransport {
                override fun isConnected(): Boolean = true
                override fun maxChunkPayloadBytes(): Int = 400
                override fun sendControl(command: String): String {
                    sentCommands.add(command)
                    return when {
                        command == "ota_info" -> """{"version":"0.4.0","board_profile":"voice_16m","slot":"app0","next_slot":"app1","state":"valid","max_bytes":3145728,"rollback_possible":false,"rollback_detected":false,"last_invalid":null,"running_sha256":""}"""
                        command.startsWith("ota_begin ") -> """{"slot":"app1","chunk_max":400,"window_bytes":800}"""
                        else -> "ok"
                    }
                }
                override fun writeDataChunk(packet: ByteArray, withResponse: Boolean) {
                    firstChunkWritten.countDown()
                    allowContinue.await(3, TimeUnit.SECONDS)
                }
                override fun flushAck(expectedTotal: Int, windowAckExpected: Boolean, timeoutMs: Long): String = "ack $expectedTotal"
                override fun waitRebootAndReconnect(timeoutMs: Long): Boolean = true
            }
        }
        val bytes = makeEsp32S3Binary(1024, version = "0.4.1")
        assertTrue(
            StandaloneAgentHost.selectOtaFirmware("fw.bin", java.io.ByteArrayInputStream(bytes)).isSuccess
        )

        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        val abortBtn = activity.findViewById<Button>(R.id.btnAbortOta)
        val progressText = activity.findViewById<TextView>(R.id.tvOtaProgress)
        activity.findViewById<Button>(R.id.btnStartOta).performClick()
        assertTrue(firstChunkWritten.await(2, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(abortBtn.isEnabled)
        abortBtn.performClick()
        allowContinue.countDown()

        val cancelDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (StandaloneAgentHost.otaState.value.active && System.nanoTime() < cancelDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("ota_abort" in sentCommands)
        assertTrue(progressText.text.toString().contains("已取消无线升级"))

        // Verify Failed outcome rendering
        StandaloneAgentHost.installTestOtaTransport { _ ->
            object : OtaTransport {
                override fun isConnected(): Boolean = true
                override fun maxChunkPayloadBytes(): Int = 400
                override fun sendControl(command: String): String =
                    if (command == "ota_info") """{"version":"0.4.0","board_profile":"voice_16m","slot":"app0","next_slot":"app1","state":"valid","max_bytes":3145728,"rollback_possible":false,"rollback_detected":false,"last_invalid":null,"running_sha256":""}"""
                    else throw HidLinkException("坏镜像拒收")
                override fun writeDataChunk(packet: ByteArray, withResponse: Boolean) = Unit
                override fun flushAck(expectedTotal: Int, windowAckExpected: Boolean, timeoutMs: Long): String = "ack $expectedTotal"
                override fun waitRebootAndReconnect(timeoutMs: Long): Boolean = false
            }
        }
        val failed = StandaloneAgentHost.runOtaUpgradeBlocking(
            app,
            com.obot.app.bridge.OtaImageValidator.validate("fw.bin", java.io.ByteArrayInputStream(bytes)),
        )
        assertTrue(failed is com.obot.app.bridge.OtaUpgradeOutcome.Failed)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(progressText.text.toString().startsWith("错误："))

        // Verify RolledBack outcome updates both tvOtaProgress and tvOtaFirmwareInfo
        StandaloneAgentHost.installTestOtaTransport { _ ->
            var booted = false
            object : OtaTransport {
                override fun isConnected(): Boolean = true
                override fun maxChunkPayloadBytes(): Int = 496
                override fun sendControl(command: String): String = when {
                    command == "ota_info" -> if (!booted) {
                        """{"version":"0.4.0","board_profile":"voice_16m","slot":"app0","next_slot":"app1","state":"valid","max_bytes":3145728,"rollback_possible":false,"rollback_detected":false,"last_invalid":null,"running_sha256":""}"""
                    } else {
                        """{"version":"0.4.0","board_profile":"voice_16m","slot":"app0","next_slot":"app1","state":"valid","max_bytes":3145728,"rollback_possible":false,"rollback_detected":true,"last_invalid":"app1","running_sha256":"old"}"""
                    }
                    command.startsWith("ota_begin ") -> """{"slot":"app1","chunk_max":496,"window_bytes":4096}"""
                    command == "ota_end" -> """{"slot":"app1","reboot":true}"""
                    else -> "ok"
                }
                override fun writeDataChunk(packet: ByteArray, withResponse: Boolean) = Unit
                override fun flushAck(expectedTotal: Int, windowAckExpected: Boolean, timeoutMs: Long): String = "ack $expectedTotal"
                override fun waitRebootAndReconnect(timeoutMs: Long): Boolean {
                    booted = true
                    return true
                }
            }
        }
        val rolledBack = StandaloneAgentHost.runOtaUpgradeBlocking(
            app,
            com.obot.app.bridge.OtaImageValidator.validate("fw.bin", java.io.ByteArrayInputStream(bytes)),
        )
        assertTrue(rolledBack is com.obot.app.bridge.OtaUpgradeOutcome.RolledBack)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(activity.findViewById<TextView>(R.id.tvOtaFirmwareInfo).text.toString().contains("app1"))
        assertTrue(progressText.text.toString().contains("已自动回滚"))

        StandaloneAgentHost.reportOtaSelectionError("无法读取所选固件文件（流不可用）")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(progressText.text.toString().contains("无法读取所选固件文件"))
        controller.pause().stop().destroy()
    }

    @Test
    fun `buildConnectedPeripheralSnapshot parses ota_info rollback fields from firmware replies`() {
        val transport = object : HidTransport {
            override fun write(line: String): String {
                val id = line.substringBefore(' ')
                return when {
                    line.startsWith("hello") -> "ok hello"
                    line.endsWith(" status") -> """$id ok {"mode":"ble_abs","usb":"asleep","ble":"ok","ble_abs":true,"path_guard":true,"keyboard":false}"""
                    line.endsWith(" wake_list") -> """$id ok {"active":"nihaoxiaozhi","words":["nihaoxiaozhi"]}"""
                    line.endsWith(" ota_info") -> """$id ok {"version":"0.4.0","board_profile":"voice_16m","slot":"app0","next_slot":"app1","state":"valid","max_bytes":3145728,"rollback_possible":false,"rollback_detected":true,"last_invalid":"app1","running_sha256":"abc"}"""
                    else -> "$id ok"
                }
            }
            override fun state(): LinkState = LinkState.CONNECTED
            override fun close() = Unit
        }
        val client = BleHidClient(transport).apply { connect() }
        val snap = StandaloneAgentHost.buildConnectedPeripheralSnapshot(client)
        assertTrue(snap.connected)
        assertEquals("0.4.0", snap.fwVersion)
        assertEquals("app0", snap.otaSlot)
        assertEquals("valid", snap.otaState)
        assertTrue(snap.otaRollbackDetected)
        assertEquals("voice_16m", snap.boardProfile)
        assertEquals("app1", snap.otaLastInvalidSlot)
        assertTrue(snap.lastError?.contains("app1") == true)
    }

    private fun bundledManifestJson(
        version: String,
        size: Int,
        sha: String,
    ): String {
        fun entry(profile: String, maxBytes: Int) = """
            "$profile": {
              "boardProfile": "$profile",
              "version": "$version",
              "chip": "esp32-s3",
              "chipId": 9,
              "fileName": "firmware_$profile.bin",
              "sizeBytes": $size,
              "sha256": "$sha",
              "maxBytes": $maxBytes
            }"""
        return """
        {
          "schema": 2,
          "profiles": {
            ${entry("generic_4m", 0x1F0000)},
            ${entry("voice_16m", 3 * 1024 * 1024)}
          }
        }
        """.trimIndent()
    }

    private fun installFakePeripheral(version: String = "0.4.0") {
        val fakeClient = BleHidClient(object : HidTransport {
            override fun write(line: String): String = "ok hello"
            override fun state(): LinkState = LinkState.CONNECTED
            override fun close() = Unit
        }).apply { connect() }
        StandaloneAgentHost.installTestPeripheral(
            client = fakeClient,
            snapshot = PeripheralStatusSnapshot(
                connected = true,
                fwVersion = version,
                boardProfile = "voice_16m",
                otaSlot = "app0",
                otaState = "valid",
            ),
        )
    }

    @Test
    fun `settings shows one click upgrade when peripheral is older and latest status when equal`() {
        AgentSettingsActivity.secretStoreFactory = { MemorySecrets() }
        val bundled = makeEsp32S3Binary(2048, version = "0.5.0")
        StandaloneAgentHost.installTestBundledFirmware(
            bundledManifestJson("0.5.0", bundled.size, sha256Hex(bundled)),
            bundled,
        )
        installFakePeripheral("0.4.0")

        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        val banner = activity.findViewById<TextView>(R.id.tvOtaUpgradeBanner)
        val oneClick = activity.findViewById<Button>(R.id.btnOneClickOta)
        val manualSelect = activity.findViewById<Button>(R.id.btnSelectOtaFirmware)
        assertTrue(banner.text.toString().contains("0.4.0"))
        assertTrue(banner.text.toString().contains("0.5.0"))
        assertTrue(oneClick.isEnabled)
        assertEquals("一键蓝牙无线升级", oneClick.text.toString())
        assertTrue("手动选包高级入口必须保留", manualSelect.isEnabled)
        assertEquals("未选择固件包", activity.findViewById<TextView>(R.id.tvOtaPackageStatus).text.toString())

        installFakePeripheral("0.5.0")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(banner.text.toString().contains("已是最新"))
        assertEquals("重新刷写内置固件", oneClick.text.toString())
        controller.pause().stop().destroy()
    }

    @Test
    fun `one click upgrade reads bundled asset streams progress and completes without file picker`() {
        AgentSettingsActivity.secretStoreFactory = { MemorySecrets() }
        val bundled = makeEsp32S3Binary(2048, version = "0.5.0")
        val sha = sha256Hex(bundled)
        StandaloneAgentHost.installTestBundledFirmware(
            bundledManifestJson("0.5.0", bundled.size, sha),
            bundled,
        )
        installFakePeripheral("0.4.0")
        val commands = java.util.Collections.synchronizedList(mutableListOf<String>())
        var expectedTotal = 0
        StandaloneAgentHost.installTestOtaTransport { _ ->
            object : OtaTransport {
                var reconnected = false
                var pending = 0
                var rxTotal = 0
                val acks = java.util.concurrent.LinkedBlockingQueue<String>()

                override fun isConnected(): Boolean = true
                override fun maxChunkPayloadBytes(): Int = 496
                override fun sendControl(command: String): String {
                    commands.add(command)
                    return when {
                        command == "ota_info" && !reconnected ->
                            """{"version":"0.4.0","board_profile":"voice_16m","slot":"app0","next_slot":"app1","state":"valid","max_bytes":3145728,"rollback_possible":false,"rollback_detected":false,"last_invalid":null,"running_sha256":""}"""
                        command == "ota_info" && reconnected ->
                            """{"version":"0.5.0","board_profile":"voice_16m","slot":"app1","next_slot":"app0","state":"valid","max_bytes":3145728,"rollback_possible":true,"rollback_detected":false,"last_invalid":null,"running_sha256":"$sha"}"""
                        command.startsWith("ota_begin ") -> {
                            expectedTotal = command.split(' ')[1].toInt()
                            """{"slot":"app1","chunk_max":496,"window_bytes":960}"""
                        }
                        command == "ota_end" -> """{"slot":"app1","reboot":true}"""
                        else -> "ok"
                    }
                }

                override fun writeDataChunk(packet: ByteArray, withResponse: Boolean) {
                    val payloadLen = packet.size - 4
                    rxTotal += payloadLen
                    pending += payloadLen
                    if (rxTotal == expectedTotal || pending >= 960 || withResponse) {
                        pending = 0
                        acks.offer("ack $rxTotal")
                    }
                }

                override fun flushAck(expectedTotal: Int, windowAckExpected: Boolean, timeoutMs: Long): String =
                    acks.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw HidLinkException("timeout")

                override fun waitRebootAndReconnect(timeoutMs: Long): Boolean {
                    reconnected = true
                    return true
                }
            }
        }

        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        activity.findViewById<Button>(R.id.btnOneClickOta).performClick()

        val progressText = activity.findViewById<TextView>(R.id.tvOtaProgress)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline && !progressText.text.toString().contains("升级成功")) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue(progressText.text.toString().contains("升级成功"))
        assertTrue(progressText.text.toString().contains("0.5.0"))
        assertTrue(commands.contains("ota_begin ${bundled.size} $sha 4096"))
        assertEquals(bundled.size, expectedTotal)
        assertEquals(
            "一键升级不得影响手动选包高级入口",
            "未选择固件包",
            activity.findViewById<TextView>(R.id.tvOtaPackageStatus).text.toString(),
        )
        controller.pause().stop().destroy()
    }

    @Test
    fun `one click upgrade proceeds without hid token in passwordless session`() {
        AgentSettingsActivity.secretStoreFactory = { MemorySecrets() }
        val bundled = makeEsp32S3Binary(2048, version = "0.5.0")
        val sha = sha256Hex(bundled)
        StandaloneAgentHost.installTestBundledFirmware(
            bundledManifestJson("0.5.0", bundled.size, sha),
            bundled,
        )
        installFakePeripheral("0.4.0")
        val requestedTokens = java.util.Collections.synchronizedList(mutableListOf<String?>())
        StandaloneAgentHost.installTestOtaTransport { _ ->
            requestedTokens.add("")
            object : OtaTransport {
                var reconnected = false
                var expectedTotal = 0
                var pending = 0
                var rxTotal = 0
                val acks = java.util.concurrent.LinkedBlockingQueue<String>()

                override fun isConnected(): Boolean = true
                override fun maxChunkPayloadBytes(): Int = 496
                override fun sendControl(command: String): String = when {
                    command == "ota_info" && !reconnected ->
                        """{"version":"0.4.0","board_profile":"voice_16m","slot":"app0","next_slot":"app1","state":"valid","max_bytes":3145728,"rollback_possible":false,"rollback_detected":false,"last_invalid":null,"running_sha256":""}"""
                    command == "ota_info" && reconnected ->
                        """{"version":"0.5.0","board_profile":"voice_16m","slot":"app1","next_slot":"app0","state":"valid","max_bytes":3145728,"rollback_possible":true,"rollback_detected":false,"last_invalid":null,"running_sha256":"$sha"}"""
                    command.startsWith("ota_begin ") -> {
                        expectedTotal = command.split(' ')[1].toInt()
                        """{"slot":"app1","chunk_max":496,"window_bytes":960}"""
                    }
                    command == "ota_end" -> """{"slot":"app1","reboot":true}"""
                    else -> "ok"
                }

                override fun writeDataChunk(packet: ByteArray, withResponse: Boolean) {
                    val payloadLen = packet.size - 4
                    rxTotal += payloadLen
                    pending += payloadLen
                    if (rxTotal == expectedTotal || pending >= 960 || withResponse) {
                        pending = 0
                        acks.offer("ack $rxTotal")
                    }
                }

                override fun flushAck(expectedTotal: Int, windowAckExpected: Boolean, timeoutMs: Long): String =
                    acks.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw HidLinkException("timeout")

                override fun waitRebootAndReconnect(timeoutMs: Long): Boolean {
                    reconnected = true
                    return true
                }
            }
        }

        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        // 免口令会话：口令输入框已移除，按钮不得再以口令缺失早退。
        activity.findViewById<Button>(R.id.btnOneClickOta).performClick()

        val progressText = activity.findViewById<TextView>(R.id.tvOtaProgress)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline && !progressText.text.toString().contains("升级成功")) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("免口令必须能发起一键升级，实际为：${progressText.text}", progressText.text.toString().contains("升级成功"))
        assertFalse(progressText.text.toString().contains("请先填写外设鉴权口令"))
        assertEquals("免口令会话以空串透传，下游回退裸 hello", listOf(""), requestedTokens)
        controller.pause().stop().destroy()
    }

    @Test
    fun `one click refuses corrupted bundled asset before any ota_begin is sent`() {
        AgentSettingsActivity.secretStoreFactory = { MemorySecrets() }
        val bundled = makeEsp32S3Binary(2048, version = "0.5.0")
        StandaloneAgentHost.installTestBundledFirmware(
            bundledManifestJson("0.5.0", bundled.size, "0".repeat(64)),
            bundled,
        )
        installFakePeripheral("0.4.0")
        var transportCreated = false
        val commands = java.util.Collections.synchronizedList(mutableListOf<String>())
        StandaloneAgentHost.installTestOtaTransport { _ ->
            transportCreated = true
            object : OtaTransport {
                override fun isConnected(): Boolean = true
                override fun maxChunkPayloadBytes(): Int = 496
                override fun sendControl(command: String): String {
                    commands.add(command)
                    return "ok"
                }
                override fun writeDataChunk(packet: ByteArray, withResponse: Boolean) = Unit
                override fun flushAck(expectedTotal: Int, windowAckExpected: Boolean, timeoutMs: Long): String =
                    "ack $expectedTotal"
                override fun waitRebootAndReconnect(timeoutMs: Long): Boolean = false
            }
        }

        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        activity.findViewById<Button>(R.id.btnOneClickOta).performClick()

        val progressText = activity.findViewById<TextView>(R.id.tvOtaProgress)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline && !progressText.text.toString().contains("SHA-256")) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue(progressText.text.toString().contains("内置固件"))
        assertTrue(progressText.text.toString().contains("SHA-256"))
        assertFalse(transportCreated)
        assertTrue(commands.none { it.startsWith("ota_begin ") })
        controller.pause().stop().destroy()
    }

    private fun firmwareRowTexts(activity: AgentSettingsActivity): String {
        val row = activity.findViewById<View>(R.id.llGroupPeripheral)
            .findViewWithTag<View>(SettingsUiBuilder.TAG_ROW_FIRMWARE_OTA) ?: return ""
        val sb = StringBuilder()
        fun visit(view: View) {
            if (view is TextView) sb.append(view.text).append('\n')
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i))
            }
        }
        visit(row)
        return sb.toString()
    }

    @Test
    fun `settings firmware row shows unknown instead of latest when peripheral version is unknown`() {
        AgentSettingsActivity.secretStoreFactory = { MemorySecrets() }
        val bundled = makeEsp32S3Binary(2048, version = "0.5.0")
        StandaloneAgentHost.installTestBundledFirmware(
            bundledManifestJson("0.5.0", bundled.size, sha256Hex(bundled)),
            bundled,
        )
        installFakePeripheral("UNKNOWN")
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        val unknownRow = firmwareRowTexts(activity)
        assertTrue("版本不可解析时分组行须呈现未知状态: $unknownRow", unknownRow.contains("版本未知"))
        assertFalse("UNKNOWN 不得误报已最新: $unknownRow", unknownRow.contains("已最新"))

        installFakePeripheral("")
        shadowOf(Looper.getMainLooper()).idle()
        val blankRow = firmwareRowTexts(activity)
        assertTrue("版本为空时分组行须呈现未知状态: $blankRow", blankRow.contains("版本未知"))
        assertFalse("空版本不得误报已最新: $blankRow", blankRow.contains("已最新"))
        controller.pause().stop().destroy()
    }

    private class SlowBundledSource(
        private val manifests: com.obot.app.bridge.BundledFirmwareManifests,
        private val bytes: ByteArray,
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
        private val loadThread: AtomicReference<Thread>,
    ) : BundledFirmwareSource {
        override fun loadManifests(): com.obot.app.bridge.BundledFirmwareManifests = manifests
        override fun openImage(fileName: String): InputStream {
            loadThread.set(Thread.currentThread())
            entered.countDown()
            release.await(3, TimeUnit.SECONDS)
            return ByteArrayInputStream(bytes)
        }
    }

    private fun countingOtaTransport(): OtaTransport = object : OtaTransport {
        override fun isConnected(): Boolean = true
        override fun maxChunkPayloadBytes(): Int = 496
        override fun sendControl(command: String): String = "ok"
        override fun writeDataChunk(packet: ByteArray, withResponse: Boolean) = Unit
        override fun flushAck(expectedTotal: Int, windowAckExpected: Boolean, timeoutMs: Long): String =
            "ack $expectedTotal"
        override fun waitRebootAndReconnect(timeoutMs: Long): Boolean = false
    }

    @Test
    fun `bundled load runs off caller thread and reserves upgrade against external path`() {
        val app = RuntimeEnvironment.getApplication()
        val bundled = makeEsp32S3Binary(2048, version = "0.5.0")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val loadThread = AtomicReference<Thread>()
        StandaloneAgentHost.installTestBundledFirmwareSource(
            SlowBundledSource(
                BundledFirmwareManifestParser.parse(
                    bundledManifestJson("0.5.0", bundled.size, sha256Hex(bundled)),
                ),
                bundled,
                entered,
                release,
                loadThread,
            ),
        )
        installFakePeripheral("0.4.0")
        val transportCreated = AtomicBoolean(false)
        StandaloneAgentHost.installTestOtaTransport { _ ->
            transportCreated.set(true)
            countingOtaTransport()
        }

        val external = makeEsp32S3Binary(1024, version = "0.4.1")
        assertTrue(
            StandaloneAgentHost.selectOtaFirmware("fw.bin", ByteArrayInputStream(external)).isSuccess,
        )

        val callerThread = Thread.currentThread()
        assertTrue(StandaloneAgentHost.startBundledOtaUpgrade(app))
        assertTrue("内置固件读取须在后台开始", entered.await(3, TimeUnit.SECONDS))
        assertFalse("读取与哈希不得同步阻塞调用方线程", loadThread.get() === callerThread)

        assertFalse("内置升级预留期间手动路径不得启动", StandaloneAgentHost.startOtaUpgrade(app))
        assertFalse("预留期间不得创建 OTA 传输", transportCreated.get())

        release.countDown()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline && !transportCreated.get()) {
            Thread.sleep(10)
        }
        assertTrue("释放后内置升级须进入 OTA 状态机", transportCreated.get())
        StandaloneAgentHost.abortOtaUpgrade()
    }

    @Test
    fun `abort during bundled load prevents upgrade and releases reservation`() {
        val app = RuntimeEnvironment.getApplication()
        val bundled = makeEsp32S3Binary(2048, version = "0.5.0")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val loadThread = AtomicReference<Thread>()
        StandaloneAgentHost.installTestBundledFirmwareSource(
            SlowBundledSource(
                BundledFirmwareManifestParser.parse(
                    bundledManifestJson("0.5.0", bundled.size, sha256Hex(bundled)),
                ),
                bundled,
                entered,
                release,
                loadThread,
            ),
        )
        installFakePeripheral("0.4.0")
        val transportCreated = AtomicBoolean(false)
        StandaloneAgentHost.installTestOtaTransport { _ ->
            transportCreated.set(true)
            countingOtaTransport()
        }

        assertTrue(StandaloneAgentHost.startBundledOtaUpgrade(app))
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        StandaloneAgentHost.abortOtaUpgrade()
        release.countDown()

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline && StandaloneAgentHost.otaState.value.phase != com.obot.app.bridge.OtaPhase.CANCELLED) {
            Thread.sleep(10)
        }
        assertEquals(com.obot.app.bridge.OtaPhase.CANCELLED, StandaloneAgentHost.otaState.value.phase)
        assertFalse("取消后不得创建 OTA 传输", transportCreated.get())
        assertFalse(StandaloneAgentHost.otaState.value.active)

        // 取消标志已被消费：不依赖用例夹具复位，再次启动内置升级必须能进入传输。
        StandaloneAgentHost.installTestBundledFirmware(
            bundledManifestJson("0.5.0", bundled.size, sha256Hex(bundled)),
            bundled,
        )
        assertTrue(StandaloneAgentHost.startBundledOtaUpgrade(app))
        val restartDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < restartDeadline && !transportCreated.get()) {
            Thread.sleep(10)
        }
        assertTrue("取消后再次启动内置升级须能进入 OTA 传输", transportCreated.get())
        StandaloneAgentHost.abortOtaUpgrade()
    }

    @Test
    fun `idle abort before bundled upgrade does not poison the next upgrade`() {
        val app = RuntimeEnvironment.getApplication()
        val bundled = makeEsp32S3Binary(2048, version = "0.5.0")
        StandaloneAgentHost.installTestBundledFirmware(
            bundledManifestJson("0.5.0", bundled.size, sha256Hex(bundled)),
            bundled,
        )
        installFakePeripheral("0.4.0")
        val transportCreated = AtomicBoolean(false)
        StandaloneAgentHost.installTestOtaTransport { _ ->
            transportCreated.set(true)
            countingOtaTransport()
        }

        // 先跑一次完整（必然失败）升级收尾，再在空闲期调用 abort 留下残留中止标志。
        assertTrue(StandaloneAgentHost.startBundledOtaUpgrade(app))
        val firstDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < firstDeadline && StandaloneAgentHost.otaState.value.phase != com.obot.app.bridge.OtaPhase.FAILED) {
            Thread.sleep(10)
        }
        assertEquals(com.obot.app.bridge.OtaPhase.FAILED, StandaloneAgentHost.otaState.value.phase)
        transportCreated.set(false)
        StandaloneAgentHost.abortOtaUpgrade()

        assertTrue(StandaloneAgentHost.startBundledOtaUpgrade(app))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline && !transportCreated.get()) {
            Thread.sleep(10)
        }
        assertTrue("空闲中止残留标志不得误取消下一次内置升级", transportCreated.get())
        StandaloneAgentHost.abortOtaUpgrade()
    }

    @Test
    fun `missing bundled asset fails upgrade without creating ota transport`() {
        val app = RuntimeEnvironment.getApplication()
        StandaloneAgentHost.installTestBundledFirmwareSource(
            object : BundledFirmwareSource {
                override fun loadManifests(): com.obot.app.bridge.BundledFirmwareManifests =
                    BundledFirmwareManifestParser.parse(
                        bundledManifestJson("0.5.0", 2048, sha256Hex(makeEsp32S3Binary(2048, version = "0.5.0"))),
                    )
                override fun openImage(fileName: String): InputStream =
                    throw java.io.FileNotFoundException("firmware.bin missing")
            },
        )
        installFakePeripheral("0.4.0")
        val transportCreated = AtomicBoolean(false)
        StandaloneAgentHost.installTestOtaTransport { _ ->
            transportCreated.set(true)
            countingOtaTransport()
        }

        assertTrue(StandaloneAgentHost.startBundledOtaUpgrade(app))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline && StandaloneAgentHost.otaState.value.phase != com.obot.app.bridge.OtaPhase.FAILED) {
            Thread.sleep(10)
        }
        assertEquals(com.obot.app.bridge.OtaPhase.FAILED, StandaloneAgentHost.otaState.value.phase)
        assertTrue(
            StandaloneAgentHost.otaState.value.errorMessage?.contains("内置固件") == true,
        )
        assertFalse(transportCreated.get())
    }

    @Test
    fun `settings no longer offers hid token field and connect stays token-free`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = MemorySecrets()
        AgentSettingsActivity.secretStoreFactory = { secrets }
        val store = LocalAgentStore(app, secrets)
        store.saveConfig(
            store.deviceConfig().copy(
                vlmProfiles = emptyList(),
                activeVlmProfileId = "",
            ),
        )
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.ACCESS_FINE_LOCATION,
        )
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        // 口令输入框已彻底移除：遍历子树不得再有口令提示的输入框。
        fun collectTexts(view: android.view.View, out: MutableList<android.view.View>) {
            out += view
            if (view is android.view.ViewGroup) {
                for (i in 0 until view.childCount) collectTexts(view.getChildAt(i), out)
            }
        }
        val all = mutableListOf<android.view.View>()
        collectTexts(activity.window.decorView, all)
        assertFalse(
            all.filterIsInstance<EditText>().any { it.hint?.toString()?.contains("口令") == true },
        )

        activity.findViewById<Button>(R.id.btnConnectPeripheral).performClick()
        val statusView = activity.findViewById<TextView>(R.id.tvConfigStatus)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (
            System.nanoTime() < deadline &&
            statusView.text.toString().contains("正在连接")
        ) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        shadowOf(Looper.getMainLooper()).idle()
        val finalStatus = statusView.text.toString()
        assertTrue("异步连接结果不应为空", finalStatus.isNotBlank())
        assertFalse("异步连接必须在时限内脱离「正在连接」，实际=$finalStatus", finalStatus.contains("正在连接"))
        assertFalse(
            "免口令连接路径不应提示口令未保存，实际=$finalStatus",
            finalStatus.contains("HID Token") || finalStatus.contains("口令"),
        )
        controller.pause().stop().destroy()
    }
}
