package com.obot.app.agent

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.Executor
import java.util.zip.ZipInputStream
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class RuntimeLogStoreTest {
    private val direct = Executor { it.run() }

    private fun newRoot(): File = Files.createTempDirectory("runtime-log-test").toFile()

    private fun store(root: File, quotaBytes: () -> Long = { 100L * 1024 * 1024 }): RuntimeLogStore =
        RuntimeLogStore(root = root, quotaBytes = quotaBytes, ioExecutor = direct)

    private fun jpeg(bytes: ByteArray = byteArrayOf(1, 2, 3, 4, 5)): String =
        Base64.getEncoder().encodeToString(bytes)

    private fun frame(seq: Long = 7, bytes: ByteArray = byteArrayOf(1, 2, 3, 4, 5)): AgentFrame =
        AgentFrame(seq = seq, jpegBase64 = jpeg(bytes), digest = "digest-$seq", capturedAtMs = 1100L)

    private fun observation(password: Boolean = true): ObservationView = ObservationView(
        foregroundPackage = "com.MobileTicket",
        foregroundLabel = "铁路12306",
        elements = listOf("@1 输入框:***(540,300)", "@2 按钮:登录(540,1200)"),
        locked = false,
        secureFrame = false,
        passwordField = password,
        lastActionSummary = "上一步点击了登录",
        screenChangedSinceLastAction = true,
        tier = ObservationTier.STRUCTURE_AND_IMAGE,
        omittedElementCount = 2,
        windowSummary = "主窗口",
    )

    private fun stepPayload(
        decision: Decision = Decision(
            actions = listOf(AgentAction.Tap(100, 200)),
            thought = "点击登录",
            frameSeq = 7,
            rawResponse = "{\"choices\":[{\"action\":{\"type\":\"tap\"}}]}",
            notes = listOf("已进入登录页"),
        ),
    ) = decision

    @Test
    fun `records structured step log and original screenshot`() {
        val root = newRoot()
        val store = store(root)
        val taskId = store.beginTask(
            goal = "买一张回家的车票",
            model = "vlm-a",
            baseUrl = "https://api.example.com/v1",
            startedAtMs = 1_000L,
            taskId = "task-1",
        )
        assertEquals("task-1", taskId)

        store.appendStep(
            taskId = taskId,
            step = 1,
            frame = frame(),
            observation = observation(),
            decision = stepPayload(),
            previous = RuntimeStepSnapshot(
                actionSummary = "已点击登录",
                receiptSummary = "页面切换到登录表单",
                outcomeTier = StepOutcomeTier.PROGRESSED.name,
                screenChanged = true,
            ),
            tools = setOf(HarnessTool.TAP, HarnessTool.TYPE),
            atMs = 1_200L,
        )
        store.finishTask(
            taskId = taskId,
            result = RunResult(LocalAgentRuntime.STATUS_FINISHED, 1, reply = "已登录"),
            finalSnapshot = RuntimeStepSnapshot(actionSummary = "已登录", stuckCount = 0),
            endedAtMs = 1_500L,
        )

        val dir = File(root, taskId)
        val meta = JSONObject(File(dir, "task.json").readText())
        assertEquals(taskId, meta.getString("task_id"))
        assertEquals("买一张回家的车票", meta.getString("goal"))
        assertEquals("vlm-a", meta.getString("model"))
        assertEquals("https://api.example.com/v1", meta.getString("base_url"))
        assertEquals(1_000L, meta.getLong("started_at_ms"))
        assertEquals(1_500L, meta.getLong("ended_at_ms"))
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, meta.getString("status"))
        assertEquals("已登录", meta.getString("reply"))

        val lines = File(dir, "steps.jsonl").readLines().map { JSONObject(it) }
        assertTrue(lines.any { it.getString("kind") == "task_start" })
        val step = lines.first { it.getString("kind") == "step" }
        assertEquals(1, step.getInt("step"))
        assertEquals(7L, step.getLong("frame_seq"))
        assertEquals("digest-7", step.getString("digest"))
        assertEquals("com.MobileTicket", step.getString("foreground_package"))
        assertEquals(ObservationTier.STRUCTURE_AND_IMAGE.name, step.getString("tier"))
        assertTrue(step.getBoolean("password_field"))
        assertEquals(2, step.getInt("omitted_element_count"))
        assertTrue(step.getJSONArray("elements").toString().contains("***"))
        assertEquals("{\"choices\":[{\"action\":{\"type\":\"tap\"}}]}", step.getString("raw_response"))
        assertTrue(step.getJSONArray("parsed_actions").toString().contains("tap"))
        assertEquals("vlm-a", step.getString("model"))
        assertEquals("https://api.example.com/v1", step.getString("base_url"))
        assertEquals("已点击登录", step.getString("previous_action_summary"))
        assertEquals("页面切换到登录表单", step.getString("previous_receipt_summary"))
        assertEquals(StepOutcomeTier.PROGRESSED.name, step.getString("previous_outcome_tier"))
        assertTrue(step.getJSONArray("tools").toString().contains("tap"))
        assertEquals("step_0001.jpg", step.getString("screenshot"))

        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), File(dir, "step_0001.jpg").readBytes())
        val end = lines.first { it.getString("kind") == "task_end" }
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, end.getString("status"))

        val summary = store.listTasks().single()
        assertEquals(taskId, summary.taskId)
        assertEquals(1, summary.stepCount)
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, summary.status)

        val read = requireNotNull(store.readTask(taskId))
        assertEquals("买一张回家的车票", read.summary.goal)
        assertTrue(read.stepsJsonl.contains("\"kind\":\"step\""))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), read.screenshots.getValue(1))
        assertTrue(store.usage().usedBytes > 0)

        // 列表接口只拿元数据与步骤号，绝不读取截图字节。
        val light = requireNotNull(store.readTaskMeta(taskId))
        assertEquals(taskId, light.summary.taskId)
        assertEquals(1, light.summary.stepCount)
        assertEquals(listOf(1), light.screenshotSteps)
        assertTrue(light.stepsJsonl.contains("\"kind\":\"step\""))
        assertNull(store.readTaskMeta("missing"))
    }

    @Test
    fun `enforces quota by evicting the oldest whole task first`() {
        val root = newRoot()
        listOf("task-a" to 1_000L, "task-b" to 2_000L, "task-c" to 3_000L).forEach { (id, started) ->
            val dir = File(root, id).apply { mkdirs() }
            File(dir, "task.json").writeText(
                JSONObject()
                    .put("task_id", id)
                    .put("goal", "g")
                    .put("started_at_ms", started)
                    .put("status", "finished")
                    .toString(),
            )
            File(dir, "step_0001.jpg").writeBytes(ByteArray(1_000))
        }

        val enforcement = RuntimeLogRetention.enforce(root, quotaBytes = 2_500L, activeTaskId = null)

        assertFalse(File(root, "task-a").exists())
        assertTrue(File(root, "task-b").exists())
        assertTrue(File(root, "task-c").exists())
        assertEquals(listOf("task-a"), enforcement.removedTaskIds)
        assertTrue(enforcement.bytesAfter <= 2_500L)
    }

    @Test
    fun `protects the active task and trims its oldest steps when it alone overflows`() {
        val root = newRoot()
        val dir = File(root, "active-task").apply { mkdirs() }
        File(dir, "task.json").writeText(
            JSONObject().put("task_id", "active-task").put("started_at_ms", 1_000L).put("status", "running").toString(),
        )
        File(dir, "step_0001.jpg").writeBytes(ByteArray(1_000))
        File(dir, "step_0002.jpg").writeBytes(ByteArray(1_000))
        File(dir, "steps.jsonl").writeText("{\"kind\":\"step\",\"step\":1}\n{\"kind\":\"step\",\"step\":2}\n")

        val enforcement = RuntimeLogRetention.enforce(root, quotaBytes = 1_500L, activeTaskId = "active-task")

        assertTrue("活跃任务目录不得被删空", dir.exists())
        assertTrue(File(dir, "task.json").exists())
        assertFalse(File(dir, "step_0001.jpg").exists())
        assertTrue(File(dir, "step_0002.jpg").exists())
        assertTrue(enforcement.bytesAfter <= 1_500L)
    }

    @Test
    fun `writes over quota are trimmed automatically and usage stays bounded`() {
        val root = newRoot()
        val limit = 8_000L
        val store = store(root) { limit }
        val taskId = store.beginTask("任务", "m", "u", 1_000L, taskId = "auto")
        store.appendStep(taskId, 1, frame(bytes = ByteArray(4_000) { 1 }), observation(), stepPayload(), null, emptySet(), 1_100L)
        store.appendStep(taskId, 2, frame(seq = 8, bytes = ByteArray(4_000) { 2 }), observation(), stepPayload(frameDecision(8)), null, emptySet(), 1_200L)

        assertTrue(store.usage().usedBytes <= limit)
        assertTrue("活跃任务目录不得被整体删空", File(root, "auto/task.json").exists())
        assertTrue(store.listTasks().any { it.taskId == "auto" })
        assertEquals(RuntimeLogRetention.totalBytes(root), store.usage().usedBytes)
    }

    @Test
    fun `finishing a task over quota trims steps instead of deleting the task`() {
        val root = newRoot()
        val limit = 8_000L
        val store = store(root) { limit }
        val taskId = store.beginTask("收尾裁剪", "m", "u", 1_000L, taskId = "finish-trim")
        store.appendStep(taskId, 1, frame(bytes = ByteArray(4_000) { 1 }), observation(), stepPayload(), null, emptySet(), 1_100L)
        store.appendStep(taskId, 2, frame(seq = 8, bytes = ByteArray(4_000) { 2 }), observation(), stepPayload(frameDecision(8)), null, emptySet(), 1_200L)
        store.finishTask(taskId, RunResult(LocalAgentRuntime.STATUS_FINISHED, 2), RuntimeStepSnapshot(), 1_300L)

        assertTrue("收尾后任务目录仍须保留", File(root, "finish-trim/task.json").exists())
        assertTrue(store.listTasks().any { it.taskId == "finish-trim" })
        assertTrue(store.usage().usedBytes <= limit)
    }

    private fun frameDecision(seq: Long) = Decision(action = AgentAction.Tap(1, 1), frameSeq = seq)

    @Test
    fun `exports a standard zip with logs and screenshots`() {
        val root = newRoot()
        val store = store(root)
        val taskId = store.beginTask("导出", "m", "u", 1_000L, taskId = "zip-task")
        store.appendStep(taskId, 1, frame(), observation(), stepPayload(), null, emptySet(), 1_200L)
        store.finishTask(taskId, RunResult(LocalAgentRuntime.STATUS_FINISHED, 1), RuntimeStepSnapshot(), 1_300L)

        val output = ByteArrayOutputStream()
        val exportedCount = store.exportZip(output)
        assertEquals(3, exportedCount)

        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                entries[entry.name] = zip.readBytes()
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        assertEquals(entries.size, exportedCount)
        assertTrue(entries.containsKey("zip-task/task.json"))
        assertTrue(entries.containsKey("zip-task/steps.jsonl"))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), entries.getValue("zip-task/step_0001.jpg"))
        assertTrue(entries.getValue("zip-task/steps.jsonl").toString(Charsets.UTF_8).contains("\"kind\":\"step\""))
    }

    @Test
    fun `retry step keeps both frames under attempt-suffixed names`() {
        val root = newRoot()
        val store = store(root)
        val taskId = store.beginTask("重试", "m", "u", 1_000L, taskId = "retry-task")
        store.appendStep(taskId, 1, frame(bytes = byteArrayOf(1)), observation(), stepPayload(), null, emptySet(), 1_100L)
        store.appendStep(taskId, 1, frame(seq = 8, bytes = byteArrayOf(2, 2)), observation(), stepPayload(frameDecision(8)), null, emptySet(), 1_200L)
        store.appendStep(taskId, 2, frame(seq = 9, bytes = byteArrayOf(3)), observation(), stepPayload(frameDecision(9)), null, emptySet(), 1_300L)

        val dir = File(root, taskId)
        val stepLines = File(dir, "steps.jsonl").readLines().map { JSONObject(it) }.filter { it.getString("kind") == "step" }
        assertEquals(
            listOf("step_0001.jpg", "step_0001_2.jpg", "step_0002.jpg"),
            stepLines.map { it.getString("screenshot") },
        )
        assertArrayEquals(byteArrayOf(1), File(dir, "step_0001.jpg").readBytes())
        assertArrayEquals(byteArrayOf(2, 2), File(dir, "step_0001_2.jpg").readBytes())
        stepLines.forEach { line -> assertTrue(File(dir, line.getString("screenshot")).isFile) }

        val read = requireNotNull(store.readTask(taskId))
        assertArrayEquals(byteArrayOf(2, 2), read.screenshots.getValue(1))
        assertArrayEquals(byteArrayOf(2, 2), requireNotNull(store.readScreenshot(taskId, 1)))
        val light = requireNotNull(store.readTaskMeta(taskId))
        assertEquals(listOf(1, 2), light.screenshotSteps)
    }

    @Test
    fun `attempt numbering resumes from persisted files after store restart`() {
        val root = newRoot()
        val first = store(root)
        val taskId = first.beginTask("重启任务", "m", "u", 1_000L, taskId = "restart-task")
        first.appendStep(taskId, 1, frame(bytes = byteArrayOf(1)), observation(), stepPayload(), null, emptySet(), 1_100L)
        first.appendStep(taskId, 1, frame(seq = 8, bytes = byteArrayOf(2)), observation(), stepPayload(frameDecision(8)), null, emptySet(), 1_200L)

        val restarted = store(root)
        restarted.appendStep(taskId, 1, frame(seq = 9, bytes = byteArrayOf(3)), observation(), stepPayload(frameDecision(9)), null, emptySet(), 1_300L)

        val dir = File(root, taskId)
        assertArrayEquals(byteArrayOf(1), File(dir, "step_0001.jpg").readBytes())
        assertArrayEquals(byteArrayOf(2), File(dir, "step_0001_2.jpg").readBytes())
        assertArrayEquals(byteArrayOf(3), File(dir, "step_0001_3.jpg").readBytes())
        val stepLines = File(dir, "steps.jsonl").readLines().map { JSONObject(it) }.filter { it.getString("kind") == "step" }
        assertEquals(
            listOf("step_0001.jpg", "step_0001_2.jpg", "step_0001_3.jpg"),
            stepLines.map { it.getString("screenshot") },
        )
    }

    @Test
    fun `active task trimming evicts screenshot and its step line as a pair`() {
        val root = newRoot()
        val dir = File(root, "paired-task").apply { mkdirs() }
        File(dir, "task.json").writeText(
            JSONObject().put("task_id", "paired-task").put("started_at_ms", 1_000L).put("status", "running").toString(),
        )
        File(dir, "step_0001.jpg").writeBytes(ByteArray(1_000))
        File(dir, "step_0002.jpg").writeBytes(ByteArray(1_000))
        val line1 = JSONObject().put("kind", "step").put("step", 1).put("screenshot", "step_0001.jpg").toString()
        val line2 = JSONObject().put("kind", "step").put("step", 2).put("screenshot", "step_0002.jpg").toString()
        val start = JSONObject().put("kind", "task_start").toString()
        File(dir, "steps.jsonl").writeText("$start\n$line1\n$line2\n")
        val totalBefore = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val quota = totalBefore - 1_000L - (line1 + "\n").toByteArray(Charsets.UTF_8).size

        val enforcement = RuntimeLogRetention.enforce(root, quotaBytes = quota, activeTaskId = "paired-task")

        assertFalse(File(dir, "step_0001.jpg").exists())
        assertTrue(File(dir, "step_0002.jpg").exists())
        val lines = File(dir, "steps.jsonl").readLines().map { JSONObject(it) }
        assertTrue(lines.none { it.optString("screenshot") == "step_0001.jpg" })
        assertTrue(lines.any { it.optString("screenshot") == "step_0002.jpg" })
        lines.filter { it.optString("screenshot").isNotBlank() }.forEach { line ->
            assertTrue(File(dir, line.getString("screenshot")).isFile)
        }
        val summary = store(root).listTasks().single()
        assertEquals(1, summary.stepCount)
        assertEquals(enforcement.bytesAfter, root.walkTopDown().filter { it.isFile }.sumOf { it.length() })
    }

    @Test
    fun `log-only active task trims oldest lines and keeps the newest`() {
        val root = newRoot()
        val dir = File(root, "log-only").apply { mkdirs() }
        File(dir, "task.json").writeText(
            JSONObject().put("task_id", "log-only").put("started_at_ms", 1_000L).put("status", "running").toString(),
        )
        val lines = (0 until 20).map { index -> """{"kind":"step","step":$index,"pad":"${"x".repeat(200)}"}""" }
        File(dir, "steps.jsonl").writeText(lines.joinToString("\n", postfix = "\n"))
        val totalBefore = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }

        val enforcement = RuntimeLogRetention.enforce(root, quotaBytes = totalBefore - 3_000L, activeTaskId = "log-only")

        val kept = File(dir, "steps.jsonl").readText()
        assertFalse(kept.contains("\"step\":0"))
        assertTrue(kept.contains("\"step\":19"))
        assertTrue(enforcement.bytesAfter <= totalBefore - 3_000L)
        assertTrue(enforcement.trimmedFiles.any { it.startsWith("steps.jsonl#") })
    }

    @Test
    fun `blocked and failure branches persist their screenshots and error fields`() {
        val root = newRoot()
        val store = store(root)
        val taskId = store.beginTask("风险任务", "m", "u", 1_000L, taskId = "risk-task")
        store.appendStep(taskId, 1, frame(bytes = byteArrayOf(1)), observation(), stepPayload(), null, emptySet(), 1_100L)
        store.appendBlocked(
            taskId = taskId,
            step = 1,
            kind = "risk_pause",
            reason = "支付风险拦截",
            snapshot = UiSnapshot("com.MobileTicket", passwordField = true),
            frame = frame(seq = 9, bytes = byteArrayOf(7, 7, 7)),
            atMs = 1_200L,
        )

        val dir = File(root, taskId)
        val lines = File(dir, "steps.jsonl").readLines().map { JSONObject(it) }
        val blocked = lines.single { it.getString("kind") == "blocked" }
        assertEquals("risk_pause", blocked.getString("blocked_kind"))
        assertEquals("支付风险拦截", blocked.getString("reason"))
        assertTrue(blocked.getBoolean("password_field"))
        assertArrayEquals(byteArrayOf(7, 7, 7), File(dir, blocked.getString("screenshot")).readBytes())
        assertArrayEquals(byteArrayOf(1), File(dir, "step_0001.jpg").readBytes())

        store.failTask(taskId, IllegalStateException("boom"), RuntimeStepSnapshot(), 1_300L)
        val afterFail = File(dir, "steps.jsonl").readLines().map { JSONObject(it) }
        val end = afterFail.single { it.getString("kind") == "task_end" }
        assertEquals("failed", end.getString("status"))
        assertEquals("boom", end.getString("error"))
        assertEquals(IllegalStateException::class.java.name, end.getString("error_type"))
        assertEquals("failed", JSONObject(File(dir, "task.json").readText()).getString("status"))
        assertEquals("failed", store.listTasks().single().status)
    }

    @Test
    fun `usage reads the in-memory index exactly and resolves quota once per task`() {
        val root = newRoot()
        var quotaCalls = 0
        val store = RuntimeLogStore(root = root, quotaBytes = { quotaCalls++; 100L * 1024 * 1024 }, ioExecutor = direct)
        val taskId = store.beginTask("索引任务", "m", "u", 1_000L, taskId = "index-task")
        repeat(3) { index ->
            store.appendStep(
                taskId, index + 1, frame(seq = (index + 1).toLong()), observation(),
                stepPayload(frameDecision((index + 1).toLong())), null, emptySet(), 1_100L + index,
            )
        }
        store.finishTask(taskId, RunResult(LocalAgentRuntime.STATUS_FINISHED, 3), RuntimeStepSnapshot(), 2_000L)

        val realBytes = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        assertEquals(realBytes, store.usage().usedBytes)
        assertEquals(100L * 1024 * 1024, store.usage().quotaBytes)
        assertEquals(1, quotaCalls)

        // 第二个任务开始时配额重新解析一次，任务内步进仍复用缓存。
        val secondTask = store.beginTask("第二任务", "m", "u", 3_000L, taskId = "index-task-2")
        store.appendStep(secondTask, 1, frame(seq = 9), observation(), stepPayload(frameDecision(9)), null, emptySet(), 3_100L)
        assertEquals(2, quotaCalls)
        assertEquals(root.walkTopDown().filter { it.isFile }.sumOf { it.length() }, store.usage().usedBytes)
    }

    @Test
    fun `byte level quota of 1001 trims back to the limit with exact index`() {
        val root = newRoot()
        val store = store(root) { 1001L }
        val taskId = store.beginTask("字节阈值", "m", "u", 1_000L, taskId = "byte-threshold")
        store.appendStep(taskId, 1, frame(bytes = ByteArray(2_000) { 1 }), observation(), stepPayload(), null, emptySet(), 1_100L)

        assertTrue(store.usage().usedBytes <= 1001L)
        assertEquals(root.walkTopDown().filter { it.isFile }.sumOf { it.length() }, store.usage().usedBytes)
        assertTrue(File(root, "byte-threshold/task.json").isFile)
    }

    @Test
    fun `sink adapter stamps the active model and forwards the raw response`() {
        val root = newRoot()
        val store = store(root)
        val adapter = RuntimeLogSinkAdapter(store) {
            testAgentConfig(vlmModel = "adapter-model", vlmBaseUrl = "https://adapter.example.com/v1")
        }
        val taskId = adapter.start("适配器任务", 1_000L)
        // 篡改 meta 中的模型为哨兵值：step 行若走 store 的 meta 回退会得到哨兵，
        // 只有 adapter 按启动时捕获的模型转发时才得到 adapter-model，以此区分两条路径。
        val metaFile = File(File(root, taskId), "task.json")
        metaFile.writeText(JSONObject(metaFile.readText()).put("model", "tampered-meta-model").toString())
        adapter.step(
            taskId, 1, frame(), observation(),
            Decision(
                actions = listOf(AgentAction.Tap(1, 2)), thought = "点击", frameSeq = 7,
                rawResponse = "{\"raw\":\"adapter-response\"}",
            ),
            null, setOf(HarnessTool.TAP),
        )
        adapter.finish(taskId, RunResult(LocalAgentRuntime.STATUS_FINISHED, 1), RuntimeStepSnapshot(), 1_500L)

        val lines = File(File(root, taskId), "steps.jsonl").readLines().map { JSONObject(it) }
        val step = lines.single { it.getString("kind") == "step" }
        assertEquals("adapter-model", step.getString("model"))
        assertEquals("https://adapter.example.com/v1", step.getString("base_url"))
        assertEquals("{\"raw\":\"adapter-response\"}", step.getString("raw_response"))
    }

    @Test
    fun `clear all removes every retained log and resets usage`() {
        val root = newRoot()
        val store = store(root)
        val taskId = store.beginTask("清除", "m", "u", 1_000L, taskId = "clear-task")
        store.appendStep(taskId, 1, frame(), observation(), stepPayload(), null, emptySet(), 1_200L)
        assertTrue(store.usage().usedBytes > 0)

        store.clearAll()

        assertEquals(0L, store.usage().usedBytes)
        assertTrue(store.listTasks().isEmpty())
    }
}
