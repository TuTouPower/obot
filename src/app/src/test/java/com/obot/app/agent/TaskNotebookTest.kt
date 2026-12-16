package com.obot.app.agent

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class TaskNotebookTest {
    private class ScriptedFrames : FrameSource {
        var seq = 1L
        val frames = mutableListOf(AgentFrame(1L, "img1", "dig-1", 100L))
        override fun latest(): AgentFrame = frames.last()
        override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame {
            val nextSeq = seq + 1
            return AgentFrame(nextSeq, "img$nextSeq", "dig-$nextSeq", nextSeq * 100L).also {
                frames.add(it)
            }
        }
    }

    private class StaticObserver : UiObserver {
        override fun snapshot(): UiSnapshot = UiSnapshot("com.shop.demo")
        override fun elements(): List<String> = listOf("商品列表")
    }

    private class RecordingActuator : Actuator {
        val executed = mutableListOf<AgentAction>()
        override fun execute(action: AgentAction): ExecutionResult {
            executed += action
            return ExecutionResult(ok = true)
        }
        override fun releaseAll() = Unit
    }

    private class NullFeedback : AgentFeedback {
        override fun notify(message: String) = Unit
    }

    @Test
    fun `notebook normalizes deduplicates and truncates entries within bounds`() {
        val notebook = TaskNotebook(maxEntries = 3, maxEntryLength = 12, maxProgressLength = 8)
        notebook.record(
            notes = listOf(
                "  A店   12元  ",
                "A店 12元",
                "这是一条特别特别特别长的商品明细记录",
                "   ",
            ),
            progress = "  1 / 4 进度超长标签  ",
        )
        notebook.record(
            notes = listOf("C店 18元", "D店 20元（超出第4条应截断）"),
            progress = null,
        )

        val snap = notebook.snapshot()
        assertEquals(3, snap.notes.size)
        assertEquals("A店 12元", snap.notes[0])
        assertEquals(12, snap.notes[1].length)
        assertTrue(snap.notes[1].endsWith("…"))
        assertEquals("C店 18元", snap.notes[2])
        assertTrue(snap.truncated)
        assertEquals(8, snap.progress?.length)
        assertTrue(snap.progress.orEmpty().endsWith("…"))

        // 验证生产默认容量与单条长度上限（30 条 / 160 字符 / 80 字符）及 truncated 提示上下文
        val defaultNotebook = TaskNotebook()
        val oversized = "超".repeat(TaskNotebook.MAX_ENTRY_LENGTH + 25)
        val longProgress = "进".repeat(TaskNotebook.MAX_PROGRESS_LENGTH + 15)
        defaultNotebook.record(
            notes = listOf(oversized) + (2..(TaskNotebook.MAX_ENTRIES + 5)).map { "默认条目$it" },
            progress = longProgress,
        )
        val defaultSnap = defaultNotebook.snapshot()
        assertEquals(TaskNotebook.MAX_ENTRIES, defaultSnap.notes.size)
        assertEquals(TaskNotebook.MAX_ENTRY_LENGTH, defaultSnap.notes[0].length)
        assertTrue(defaultSnap.notes[0].endsWith("…"))
        assertEquals(TaskNotebook.MAX_PROGRESS_LENGTH, defaultSnap.progress?.length)
        assertTrue(defaultSnap.truncated)

        val truncReq = JSONObject(
            VlmRequestBuilder.build(
                config = testAgentConfig(vlmModel = "qwen-vl"),
                goal = "统计超长列表",
                frame = AgentFrameView("b64", 1080, 2400),
                observation = ObservationView(foregroundPackage = "com.shop.demo", notebook = defaultSnap),
                memory = emptyList(),
                step = 3,
                frameSeq = 5L,
            )
        )
        val truncText = truncReq.getJSONArray("messages").getJSONObject(1)
            .getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(truncText.contains("已达容量上限，超出部分已截断"))
    }

    @Test
    fun `action parser and request builder extract and inject note notes and progress alongside actions`() {
        val payload = JSONObject().put(
            "choices",
            JSONArray().put(
                JSONObject().put(
                    "message",
                    JSONObject().put(
                        "content",
                        JSONObject()
                            .put("thought", "记录A店价格并上滑翻页")
                            .put("risk", false)
                            .put("frame_seq", 3)
                            .put("note", "  A店 冰美式 12元 ")
                            .put("notes", JSONArray().put("B店 冰美式 15元").put(JSONObject.NULL).put("  "))
                            .put("progress", "2/3")
                            .put(
                                "action",
                                JSONObject()
                                    .put("type", "swipe")
                                    .put("x1", 500)
                                    .put("y1", 750)
                                    .put("x2", 500)
                                    .put("y2", 350),
                            )
                            .toString(),
                    ),
                ),
            ),
        )
        val decision = ActionParser.parse(payload.toString())
        assertNull(decision.error)
        assertTrue(decision.action is AgentAction.Swipe)
        assertEquals(listOf("A店 冰美式 12元", "B店 冰美式 15元"), decision.notes)
        assertEquals("2/3", decision.progress)

        val nullFields = JSONObject().put(
            "choices",
            JSONArray().put(
                JSONObject().put(
                    "message",
                    JSONObject().put(
                        "content",
                        JSONObject()
                            .put("thought", "询问确认")
                            .put("frame_seq", 4)
                            .put("note", JSONObject.NULL)
                            .put("progress", "")
                            .put("ask_user", "请确认")
                            .toString(),
                    ),
                ),
            ),
        )
        val askDecision = ActionParser.parse(nullFields.toString())
        assertEquals("请确认", askDecision.askUser)
        assertTrue(askDecision.notes.isEmpty())
        assertNull(askDecision.progress)

        val requestJson = JSONObject(
            VlmRequestBuilder.build(
                config = testAgentConfig(vlmModel = "qwen-vl"),
                goal = "对比三家咖啡",
                frame = AgentFrameView("b64", 1080, 2400),
                observation = ObservationView(
                    foregroundPackage = "com.shop.demo",
                    notebook = NotebookSnapshot(
                        notes = listOf("A店 冰美式 12元", "B店 冰美式 15元"),
                        progress = "2/3",
                    ),
                ),
                memory = listOf("prefer=无糖"),
                step = 2,
                frameSeq = 4,
            )
        )
        val userText = requestJson
            .getJSONArray("messages")
            .getJSONObject(1)
            .getJSONArray("content")
            .getJSONObject(0)
            .getString("text")
        assertTrue(userText.contains("当前任务小账本（进度：2/3）"))
        assertTrue(userText.contains("1. A店 冰美式 12元"))
        assertTrue(userText.contains("2. B店 冰美式 15元"))
    }

    @Test
    fun `runtime injects notebook entries across steps deduplicates co-occurs with actions and isolates tasks`() {
        val seenNotebooks = mutableListOf<NotebookSnapshot>()
        val scripted = mutableListOf(
            Decision(
                action = AgentAction.Swipe(500, 720, 500, 320, 350),
                thought = "记下A店并翻页",
                frameSeq = 1L,
                notes = listOf("A店 冰美式 12元"),
                progress = "1/3",
            ),
            Decision(
                action = AgentAction.Tap(400, 500),
                thought = "B店重复条目去重并补充C店前点开",
                frameSeq = 2L,
                notes = listOf("A店 冰美式 12元", "B店 冰美式 15元"),
                progress = "2/3",
            ),
            Decision(
                action = AgentAction.Finish,
                thought = "三店核对完毕",
                reply = "三家店同款冰美式最低为 A 店 12 元",
                frameSeq = 3L,
                notes = listOf("C店 冰美式 18元"),
                progress = "3/3",
            ),
        )
        val actuator = RecordingActuator()
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 5, stuckThreshold = 3),
            frames = ScriptedFrames(),
            observer = StaticObserver(),
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ): Decision {
                    seenNotebooks += observation.notebook
                    return scripted.removeAt(0)
                }
            },
            actuator = actuator,
            feedback = NullFeedback(),
            stop = HardStopController(),
        )

        val result = runtime.run("比价三家店冰美式")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, result.status)
        assertEquals("三家店同款冰美式最低为 A 店 12 元", result.reply)
        assertEquals("3/3", result.noteProgress)
        assertEquals(
            listOf(
                AgentAction.Swipe(500, 720, 500, 320, 350),
                AgentAction.Tap(400, 500),
            ),
            actuator.executed,
        )
        assertEquals(actuator.executed, result.actions)
        assertEquals(
            listOf("A店 冰美式 12元", "B店 冰美式 15元", "C店 冰美式 18元"),
            result.notes,
        )
        assertEquals(3, seenNotebooks.size)
        assertEquals(NotebookSnapshot(), seenNotebooks[0])
        assertEquals(NotebookSnapshot(listOf("A店 冰美式 12元"), "1/3"), seenNotebooks[1])
        assertEquals(NotebookSnapshot(listOf("A店 冰美式 12元", "B店 冰美式 15元"), "2/3"), seenNotebooks[2])

        // 复用同一个 LocalAgentRuntime 实例连续执行第二个任务：小账本必须完全清空，不串入上一任务账单
        seenNotebooks.clear()
        scripted += Decision(
            action = AgentAction.Finish,
            reply = "新任务完成",
            frameSeq = 4L,
        )
        val secondResult = runtime.run("查天气")
        assertEquals(listOf(NotebookSnapshot()), seenNotebooks)
        assertTrue(secondResult.notes.isEmpty())
        assertNull(secondResult.noteProgress)
    }

    @Test
    fun `action chains ask_user max_steps preserve notes while stale frame does not pollute notebook`() {
        val staleFirst = mutableListOf(
            Decision(
                action = AgentAction.Tap(100, 100),
                frameSeq = 999L,
                notes = listOf("过期帧脏条目不应入账"),
                progress = "错误进度",
            ),
        )
        val staleRuntime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 4, stuckThreshold = 3),
            frames = ScriptedFrames(),
            observer = StaticObserver(),
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ): Decision = staleFirst.removeAt(0)
            },
            actuator = RecordingActuator(),
            feedback = NullFeedback(),
            stop = HardStopController(),
        )
        val staleResult = staleRuntime.run("过期帧场景")
        assertEquals(LocalAgentRuntime.STATUS_BLOCKED_STALE, staleResult.status)
        assertTrue(staleResult.notes.isEmpty())
        assertNull(staleResult.noteProgress)

        val chainAndAskScript = mutableListOf(
            Decision(
                actions = listOf(
                    AgentAction.Tap(200, 300),
                    AgentAction.Swipe(500, 750, 500, 300, 300),
                ),
                frameSeq = 1L,
                notes = listOf("星巴克 拿铁 30元"),
                progress = "1/2",
            ),
            Decision(
                askUser = "是否继续加购瑞幸？",
                frameSeq = 2L,
                notes = listOf("瑞幸 生椰 14元"),
                progress = "2/2",
            ),
        )
        val chainActuator = RecordingActuator()
        val askRuntime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 5, stuckThreshold = 3),
            frames = ScriptedFrames(),
            observer = StaticObserver(),
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ): Decision = chainAndAskScript.removeAt(0)
            },
            actuator = chainActuator,
            feedback = NullFeedback(),
            stop = HardStopController(),
        )
        val askResult = askRuntime.run("比价拿铁")
        assertEquals(LocalAgentRuntime.STATUS_ASK_USER, askResult.status)
        assertEquals(
            listOf(
                AgentAction.Tap(200, 300),
                AgentAction.Swipe(500, 750, 500, 300, 300),
            ),
            chainActuator.executed,
        )
        assertEquals(chainActuator.executed, askResult.actions)
        assertEquals(listOf("星巴克 拿铁 30元", "瑞幸 生椰 14元"), askResult.notes)
        assertEquals("2/2", askResult.noteProgress)

        val maxStepsRuntime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 1, stuckThreshold = 3),
            frames = ScriptedFrames(),
            observer = StaticObserver(),
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ): Decision = Decision(
                    action = AgentAction.Swipe(500, 700, 500, 300, 300),
                    frameSeq = frame.seq,
                    notes = listOf("麦咖啡 15元"),
                    progress = "1/3",
                )
            },
            actuator = RecordingActuator(),
            feedback = NullFeedback(),
            stop = HardStopController(),
        )
        val maxResult = maxStepsRuntime.run("统计咖啡")
        assertEquals(LocalAgentRuntime.STATUS_MAX_STEPS, maxResult.status)
        assertEquals(listOf("麦咖啡 15元"), maxResult.notes)
        assertEquals("1/3", maxResult.noteProgress)
    }

    @Test
    fun `controller persists notebook to encrypted store without plaintext leak and supports backup restore`() {
        val app = RuntimeEnvironment.getApplication()
        val secrets = InMemorySecretStore()
        val store = LocalAgentStore(app, secrets)
        val config = testAgentConfig(
            vlmBaseUrl = "https://vlm.example.com",
            vlmApiKey = "secret-vlm",
            vlmModel = "gpt-4o",
        )
        store.saveConfig(config)

        val responses = ArrayDeque(
            listOf(
                JSONObject().put(
                    "choices",
                    JSONArray().put(
                        JSONObject().put(
                            "message",
                            JSONObject().put(
                                "content",
                                JSONObject()
                                    .put("frame_seq", 1)
                                    .put("note", "美团外卖 32.5元")
                                    .put("progress", "1/2")
                                    .put("action", JSONObject().put("type", "swipe").put("x1", 500).put("y1", 700).put("x2", 500).put("y2", 300))
                                    .toString(),
                            ),
                        ),
                    ),
                ).toString(),
                JSONObject().put(
                    "choices",
                    JSONArray().put(
                        JSONObject().put(
                            "message",
                            JSONObject().put(
                                "content",
                                JSONObject()
                                    .put("frame_seq", 2)
                                    .put("note", "滴滴打车 27.5元")
                                    .put("progress", "2/2")
                                    .put("reply", "本周美团与打车共支出 60.0 元")
                                    .put("action", JSONObject().put("type", "finish"))
                                    .toString(),
                            ),
                        ),
                    ),
                ).toString(),
                JSONObject().put(
                    "choices",
                    JSONArray().put(
                        JSONObject().put(
                            "message",
                            JSONObject().put(
                                "content",
                                JSONObject()
                                    .put("frame_seq", 1)
                                    .put("reply", "第二任务无摘录已完成")
                                    .put("action", JSONObject().put("type", "finish"))
                                    .toString(),
                            ),
                        ),
                    ),
                ).toString(),
            )
        )
        val capturedRequestTexts = mutableListOf<String>()
        val fakeHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val reqBuffer = okio.Buffer()
                chain.request().body?.writeTo(reqBuffer)
                val reqJson = JSONObject(reqBuffer.readUtf8())
                val reqText = reqJson.getJSONArray("messages").getJSONObject(1)
                    .getJSONArray("content").getJSONObject(0).getString("text")
                capturedRequestTexts.add(reqText)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(responses.removeFirst().toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val controller = LocalAgentController(
            store = store,
            config = config,
            frames = ScriptedFrames(),
            observer = StaticObserver(),
            actuator = RecordingActuator(),
            feedback = NullFeedback(),
            httpClient = fakeHttp,
            stop = HardStopController(),
        )
        val result = controller.runGoalBlocking("统计本周外卖和打车开销")
        assertEquals("本周美团与打车共支出 60.0 元", result.reply)
        assertEquals(listOf("美团外卖 32.5元", "滴滴打车 27.5元"), result.notes)
        assertEquals(2, capturedRequestTexts.size)
        assertFalse(capturedRequestTexts[0].contains("当前任务小账本"))
        assertTrue(capturedRequestTexts[1].contains("当前任务小账本（进度：1/2）"))
        assertTrue(capturedRequestTexts[1].contains("1. 美团外卖 32.5元"))

        // 同一控制器与存储连续跑第二个无摘录任务：第二任务真实请求体与落盘记录不得包含第一任务小账本
        val secondController = LocalAgentController(
            store = store,
            config = config,
            frames = ScriptedFrames(),
            observer = StaticObserver(),
            actuator = RecordingActuator(),
            feedback = NullFeedback(),
            httpClient = fakeHttp,
            stop = HardStopController(),
        )
        val secondControllerResult = secondController.runGoalBlocking("打开日历")
        assertTrue(secondControllerResult.notes.isEmpty())
        assertEquals(3, capturedRequestTexts.size)
        assertFalse(capturedRequestTexts[2].contains("美团外卖"))

        val records = store.loadRecords()
        assertEquals(2, records.size)
        val firstTaskRecord = records.first { it.goal == "统计本周外卖和打车开销" }
        val secondTaskRecord = records.first { it.goal == "打开日历" }
        assertEquals(listOf("美团外卖 32.5元", "滴滴打车 27.5元"), firstTaskRecord.notes)
        assertEquals("2/2", firstTaskRecord.noteProgress)
        assertTrue(secondTaskRecord.notes.isEmpty())

        // 空白 noteProgress 在 AgentState 编解码及 store 持久化严格往返下保持对称，且 blocked 状态中文标签映射完整
        val blankProgressState = AgentState(
            records = listOf(
                TaskRecord(
                    id = "blank-progress",
                    goal = "空白进度往返",
                    status = LocalAgentRuntime.STATUS_BLOCKED_EXECUTION,
                    reply = "",
                    steps = 1,
                    createdAtMs = 42L,
                    notes = listOf("条目1"),
                    noteProgress = "   ",
                )
            )
        )
        assertEquals(blankProgressState, AgentState.decode(blankProgressState.encode()))
        assertEquals("任务输入受阻", TaskSummaryFormatter.statusLabel(LocalAgentRuntime.STATUS_BLOCKED_GOAL))
        assertEquals("决策无效中止", TaskSummaryFormatter.statusLabel(LocalAgentRuntime.STATUS_BLOCKED_DECISION))
        assertEquals("执行失败中止", TaskSummaryFormatter.statusLabel(LocalAgentRuntime.STATUS_BLOCKED_EXECUTION))

        // 同毫秒连续 append 两笔记录时，loadRecords().first() 必须指向最新追加的后一笔
        val tieTs = System.currentTimeMillis() + 10_000L
        store.append(TaskRecord("tie-1", "旧同毫秒任务", "finished", createdAtMs = tieTs), nowMs = tieTs)
        store.append(TaskRecord("tie-2", "新同毫秒任务", "finished", createdAtMs = tieTs), nowMs = tieTs)
        assertEquals("tie-2", store.loadRecords().first().id)
        assertEquals(listOf("tie-2", "tie-1"), store.loadRecords().filter { it.createdAtMs == tieTs }.map { it.id })

        // 不允许将小账本写入未加密 SharedPreferences
        val plainPrefs = app.getSharedPreferences("local_agent", Context.MODE_PRIVATE).all
        assertTrue(plainPrefs.isEmpty())
        val retiredSharePrefs = app.getSharedPreferences("screen_receiver", Context.MODE_PRIVATE).all
        assertTrue(retiredSharePrefs.isEmpty())

        // 任务记录缺 notes / note_progress 字段时须无缝反序列化，加密备份恢复需完整保真
        val legacyJson = """
            {"version":2,"config":{"vlm_profiles":[{"id":"p","display_name":"gpt-4o","template":"CUSTOM_OPENAI_COMPATIBLE","base_url":"https://vlm.example.com","api_key":"secret-vlm","model":"gpt-4o"}],"active_vlm_profile_id":"p","hid_token":"","scope_mode":"DAILY","announce_steps":false,"max_steps":40,"stuck_threshold":3,"capture_short_side":720,"max_history":30,"history_days":7},"task_records":[{"id":"legacy-1","goal":"旧任务","status":"finished","reply":"ok","steps":1,"createdAtMs":123}],"user_memory":{},"pairing":null}
        """.trimIndent()
        val legacyDecoded = AgentState.decode(legacyJson)
        assertEquals(1, legacyDecoded.records.size)
        assertTrue(legacyDecoded.records[0].notes.isEmpty())
        assertNull(legacyDecoded.records[0].noteProgress)

        val passphrase = "strong-backup-passphrase".toCharArray()
        val backup = store.exportBackup(passphrase)
        store.verifyBackup(backup, passphrase)
        assertFalse(backup.contains("美团外卖"))

        val targetSecrets = InMemorySecretStore()
        val restoredStore = LocalAgentStore(app, targetSecrets)
        restoredStore.restoreBackup(backup, passphrase)
        val restoredRecords = restoredStore.loadRecords()
        val restoredBilling = restoredRecords.first { it.goal == "统计本周外卖和打车开销" }
        assertEquals(listOf("美团外卖 32.5元", "滴滴打车 27.5元"), restoredBilling.notes)
        assertEquals("2/2", restoredBilling.noteProgress)
        passphrase.fill('\u0000')
    }
}
