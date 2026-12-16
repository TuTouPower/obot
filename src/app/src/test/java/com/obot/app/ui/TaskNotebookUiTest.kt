package com.obot.app.ui

import com.obot.app.agent.testAgentConfig
import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.obot.app.R
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.InMemorySecretStore
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.RunResult
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.agent.TaskRecord
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 原单张 cardLatestTask 已升级为微信式完整历史对话流（每条任务独立呈现用户气泡 + AI 结果/比价小账本卡片 + 一键复制）；
 * 本测试验证空态欢迎引导、多条历史对话与小账本摘录展示、按条复制及实时流式追加更新。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class TaskNotebookUiTest {
    private class DummyProbe : TtsHealthProbe {
        override fun isEngineReady(): Boolean = true
        override fun isChineseOfflineAvailable(): Boolean = true
        override fun speakTestPhrase(text: String, onDone: () -> Unit, onError: (String) -> Unit) = Unit
        override fun shutdown() = Unit
    }

    @Before
    fun setUp() {
        StandaloneAgentHost.resetForTest()
    }

    @After
    fun tearDown() {
        MainActivity.secretStoreFactory = null
        MainActivity.ttsProbeFactory = null
        StandaloneAgentHost.resetForTest()
    }

    @Test
    fun `chat stream renders welcome state then chronological task cards with notebook comparison and copy`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        MainActivity.secretStoreFactory = { secrets }
        LocalAgentStore(app, secrets).saveConfig(testAgentConfig())
        MainActivity.ttsProbeFactory = { _, _ -> DummyProbe() }

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()
        val stream = activity.findViewById<LinearLayout>(R.id.llChatStream)

        // 空记录时展示自然欢迎气泡，而非空白死页面或假历史记录
        assertTrue(collectAllText(stream).contains("我是欧宝"))

        val store = LocalAgentStore(app, secrets)
        store.append(
            TaskRecord(
                id = "rec-1",
                goal = "对比三家咖啡价格",
                status = "finished",
                reply = "A 店冰美式 12 元最低",
                steps = 3,
                createdAtMs = 10_000L,
                notes = listOf("A店：¥12 最低", "B店：¥15", "C店：¥18"),
                noteProgress = "3/3",
                source = TaskRecord.SOURCE_VOICE,
                wakeWord = "嗨小欧",
            ),
            nowMs = 10_000L,
        )

        controller.pause().resume()
        shadowOf(Looper.getMainLooper()).idle()

        val renderedText = collectAllText(stream)
        assertTrue(renderedText.contains("对比三家咖啡价格"))
        assertTrue(renderedText.contains("嗨小欧"))
        assertTrue(renderedText.contains("A 店冰美式 12 元最低"))
        assertTrue(renderedText.contains("¥12 最低"))
        assertTrue(renderedText.contains("3/3"))

        val copyBtn = stream.findViewWithTag<View>(ChatStreamRenderer.TAG_COPY_BTN_PREFIX + "rec-1")
        assertNotNull(copyBtn)
        copyBtn.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
        assertNotNull(copied)
        assertTrue(copied!!.contains("A 店冰美式 12 元最低"))
        assertTrue(copied.contains("1. A店：¥12 最低"))

        // 追加追问气泡与新完成任务时，历史对话不丢失且按时间顺序完整保留
        store.append(
            TaskRecord(
                id = "rec-2",
                goal = "确认支付金额",
                status = "ask_user",
                reply = "请确认是否支付 38 元？",
                steps = 2,
                createdAtMs = 20_000L,
            ),
            nowMs = 20_000L,
        )
        store.saveConfig(
            testAgentConfig(
                vlmBaseUrl = "https://vlm.example.com",
                vlmApiKey = "vlm-k",
                vlmModel = "gpt-4o",
            )
        )
        StandaloneAgentHost.runManagedGoal(
            appContext = app,
            goal = "核对今日外卖与打车明细",
            store = store,
            onStatus = {},
            notifyVoiceFollowUp = false,
            runner = { _, goalText, targetStore, _, _, _, _ ->
                targetStore.append(
                    TaskRecord(
                        id = "rec-3",
                        goal = goalText,
                        status = "finished",
                        reply = "今日共花费 55 元",
                        steps = 2,
                        createdAtMs = 30_000L,
                        notes = listOf("外卖：35 元", "打车：20 元"),
                        noteProgress = "2/2",
                    ),
                    nowMs = 30_000L,
                )
                RunResult(
                    status = "finished",
                    stepsExecuted = 2,
                    reply = "今日共花费 55 元",
                    notes = listOf("外卖：35 元", "打车：20 元"),
                    noteProgress = "2/2",
                )
            },
        )
        shadowOf(Looper.getMainLooper()).idle()

        val updatedText = collectAllText(stream)
        assertTrue("早期历史消息仍保留在对话流中", updatedText.contains("对比三家咖啡价格"))
        assertTrue("中间追问气泡保留在对话流中", updatedText.contains("请确认是否支付 38 元？"))
        assertTrue("最新完成卡片实时追加到底部", updatedText.contains("今日共花费 55 元"))

        store.append(
            TaskRecord(
                id = "rec-chat",
                goal = "为什么无法打开",
                status = "finished",
                reply = "因为刚才猜测的包名不对。",
                steps = 0,
                createdAtMs = 40_000L,
            ),
            nowMs = 40_000L,
        )
        controller.pause().resume()
        shadowOf(Looper.getMainLooper()).idle()
        val withChatText = collectAllText(stream)
        assertTrue("零步纯对话应显示答复气泡", withChatText.contains("因为刚才猜测的包名不对。"))
        assertFalse("零步纯对话不应套用任务步数卡片", withChatText.contains("0 步"))

        controller.pause().stop().destroy()
    }

    private fun collectAllText(root: View): String {
        val sb = StringBuilder()
        fun visit(v: View) {
            if (v is TextView && v.visibility == View.VISIBLE) {
                sb.append(v.text).append('\n')
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) visit(v.getChildAt(i))
            }
        }
        visit(root)
        return sb.toString()
    }
}
