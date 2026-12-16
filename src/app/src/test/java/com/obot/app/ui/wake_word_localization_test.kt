package com.obot.app.ui

import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.obot.app.agent.AgentScopeMode
import com.obot.app.agent.LocalAgentRuntime
import com.obot.app.agent.TaskRecord
import com.obot.app.agent.LiveSessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class WakeWordLocalizationTest {
    private fun collectTexts(root: View): List<String> {
        val texts = mutableListOf<String>()
        fun walk(view: View) {
            if (view is TextView) texts += view.text.toString()
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(root)
        return texts
    }

    @Test
    fun `maps all 13 firmware wake word ids to localized chinese or friendly labels`() {
        val expected = mapOf(
            "nihaoxiaozhi" to "你好小智",
            "sophia" to "Sophia",
            "hiandy" to "Hi Andy",
            "hijason" to "Hi Jason",
            "hijoy" to "Hi Joy",
            "hitelly" to "Hi Telly",
            "hijolly" to "Hi Jolly",
            "xiaoyutongxue" to "小宇同学",
            "haixiaoou" to "嗨小欧",
            "haixiaoxiang" to "嗨小象",
            "haixiaowu" to "Hi 小巫",
            "hixiaoxing" to "Hi 小星",
            "himiaomiao" to "Hi 喵喵",
        )
        expected.forEach { (id, label) ->
            assertEquals(label, WakeWordLabels.displayName(id))
            assertEquals(label, WakeWordLabels.displayName(id.uppercase()))
        }
        assertEquals("unknown_id", WakeWordLabels.displayName("unknown_id"))
        assertEquals("", WakeWordLabels.displayName("  "))
    }

    @Test
    fun `chat stream and readiness checkup show localized wake word labels instead of raw pinyin`() {
        val context = RuntimeEnvironment.getApplication()
        val emptyContainer = LinearLayout(context)
        ChatStreamRenderer.renderChatStream(
            context = context,
            container = emptyContainer,
            records = emptyList(),
            liveSession = LiveSessionState(),
            activeWakeWord = "haixiaoou",
            copiedRecordId = null,
            scopeMode = AgentScopeMode.DAILY,
            onCopyRecord = {},
            onQuickSuggestion = {},
            onResumeHandoff = {},
        )
        val emptyTexts = collectTexts(emptyContainer).joinToString("\n")
        assertTrue("空态欢迎语应显示「嗨小欧」: $emptyTexts", emptyTexts.contains("“嗨小欧”"))
        assertFalse("空态欢迎语不得直接显示拼音 haixiaoou: $emptyTexts", emptyTexts.contains("haixiaoou"))

        val historyContainer = LinearLayout(context)
        ChatStreamRenderer.renderChatStream(
            context = context,
            container = historyContainer,
            records = listOf(
                TaskRecord(
                    id = "rec-1",
                    goal = "打开天气",
                    status = LocalAgentRuntime.STATUS_FINISHED,
                    reply = "已打开天气",
                    steps = 1,
                    createdAtMs = 1_700_000_000_000L,
                    source = TaskRecord.SOURCE_VOICE,
                    wakeWord = "xiaoyutongxue",
                )
            ),
            liveSession = LiveSessionState(),
            activeWakeWord = "haixiaoou",
            copiedRecordId = null,
            scopeMode = AgentScopeMode.DAILY,
            onCopyRecord = {},
            onQuickSuggestion = {},
            onResumeHandoff = {},
        )
        val historyTexts = collectTexts(historyContainer)
        assertTrue("语音消息来源应显示中文小宇同学: $historyTexts", historyTexts.any { it.contains("小宇同学") })
        assertFalse("语音消息来源不得显示拼音 xiaoyutongxue: $historyTexts", historyTexts.any { it.contains("xiaoyutongxue") })

        val report = ReadinessDiagnostics.evaluate(
            ReadinessInput(
                accessibilityBound = true,
                hasWriteSecureSettings = true,
                notificationsEnabled = true,
                bluetoothConnectGranted = true,
                hasBondedPeripheral = true,
                peripheralConnected = true,
                blePaired = true,
                pairingWindowOpen = false,
                pairingWindowRemainingSec = 0,
                ttsEngineReady = true,
                chineseOfflineTtsAvailable = true,
                offlineAsrReady = true,
                activeWakeWord = "nihaoxiaozhi",
                wakeWordsCount = 13,
                localStoreHealthy = true,
                vlmBaseUrlConfigured = true,
                vlmApiKeyConfigured = true,
                vlmModelConfigured = true,
                vlmValidationError = null,
            )
        )
        val reason = report.item("asr_and_wake")!!.reason
        assertTrue("体检详情应显示中文你好小智: $reason", reason.contains("你好小智"))
        assertFalse("体检详情不得暴露拼音 nihaoxiaozhi: $reason", reason.contains("nihaoxiaozhi"))
    }
}
