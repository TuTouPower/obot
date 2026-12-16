package com.obot.app.agent

/** 小账本单条带步号与来源应用/页面元数据的摘录（t059）。 */
internal data class NotebookEntry(
    val text: String,
    val step: Int = 0,
    val source: String = "",
)

/** 当前任务小账本的不可变只读快照（entries 承载步号与来源，保持主构造相等性向后兼容）。 */
internal data class NotebookSnapshot(
    val notes: List<String> = emptyList(),
    val progress: String? = null,
    val truncated: Boolean = false,
) {
    var entries: List<NotebookEntry> = emptyList()
        internal set

    fun withEntries(entries: List<NotebookEntry>): NotebookSnapshot = also {
        it.entries = entries
    }
}

/**
 * 单任务工作草稿本（随身小账本）：
 * - 按任务生命周期新建并严格隔离；
 * - 标准化空白后对完全相同条目自动去重（保持首次记录顺序）；
 * - 强制约束单条长度、进度标签长度与总条数上限，防请求上下文膨胀。
 */
internal class TaskNotebook(
    private val maxEntries: Int = MAX_ENTRIES,
    private val maxEntryLength: Int = MAX_ENTRY_LENGTH,
    private val maxProgressLength: Int = MAX_PROGRESS_LENGTH,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(maxEntryLength > 1) { "maxEntryLength must be > 1" }
        require(maxProgressLength > 1) { "maxProgressLength must be > 1" }
    }

    private val entryMap = LinkedHashMap<String, NotebookEntry>()
    private var latestProgress: String? = null
    private var overflowTruncated = false

    fun record(
        notes: List<String>,
        progress: String?,
        step: Int = 0,
        source: String = "",
    ): List<String> {
        normalize(progress, maxProgressLength)?.let { latestProgress = it }
        val cleanSource = normalize(source, MAX_PROGRESS_LENGTH).orEmpty()
        val newlyAdded = mutableListOf<String>()
        for (raw in notes) {
            val normalized = normalize(raw, maxEntryLength) ?: continue
            if (entryMap.containsKey(normalized)) continue
            if (entryMap.size >= maxEntries) {
                overflowTruncated = true
                continue
            }
            entryMap[normalized] = NotebookEntry(text = normalized, step = step, source = cleanSource)
            newlyAdded += normalized
        }
        return newlyAdded
    }

    fun snapshot(): NotebookSnapshot = NotebookSnapshot(
        notes = entryMap.keys.toList(),
        progress = latestProgress,
        truncated = overflowTruncated,
    ).withEntries(entryMap.values.toList())

    private fun normalize(raw: String?, limit: Int): String? {
        val collapsed = raw?.trim()?.replace(WHITESPACE_REGEX, " ").orEmpty()
        if (collapsed.isEmpty()) return null
        if (collapsed.length <= limit) return collapsed
        return collapsed.take(limit - 1) + "…"
    }

    companion object {
        const val MAX_ENTRIES = 30
        const val MAX_ENTRY_LENGTH = 160
        const val MAX_PROGRESS_LENGTH = 80
        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}

/** 任务结果与小账本摘录的纯文本格式化器，供界面展示与剪贴板复制共用。 */
internal object TaskSummaryFormatter {
    fun statusLabel(status: String): String = when (status) {
        LocalAgentRuntime.STATUS_FINISHED -> "已完成"
        LocalAgentRuntime.STATUS_FINISHED_PARTIAL -> "部分完成"
        LocalAgentRuntime.STATUS_FINISHED_BLOCKED -> "受阻结束"
        LocalAgentRuntime.STATUS_ASK_USER -> "待确认"
        LocalAgentRuntime.STATUS_MAX_STEPS -> "已达步数上限"
        LocalAgentRuntime.STATUS_MAX_TIME -> "已达时间上限"
        LocalAgentRuntime.STATUS_STOPPED -> "已停止"
        LocalAgentRuntime.STATUS_STOPPED_STUCK -> "无变化中止"
        LocalAgentRuntime.STATUS_BLOCKED_NON_MULTIMODAL -> "多模态不兼容中止"
        LocalAgentRuntime.STATUS_BLOCKED_GOAL -> "任务输入受阻"
        LocalAgentRuntime.STATUS_BLOCKED_DECISION -> "决策无效中止"
        LocalAgentRuntime.STATUS_BLOCKED_EXECUTION -> "执行失败中止"
        LocalAgentRuntime.STATUS_BLOCKED_RISK -> "停手待本人处理"
        LocalAgentRuntime.STATUS_BLOCKED_STALE -> "画面过期暂停"
        else -> status
    }

    fun formatMeta(record: TaskRecord): String = buildString {
        append("任务：").append(record.goal)
        append("（").append(statusLabel(record.status))
        append(" · ").append(record.steps).append(" 步")
        record.noteProgress?.takeIf { it.isNotBlank() }?.let { progress ->
            append(" · 进度：").append(progress)
        }
        append("）")
    }

    fun formatReply(record: TaskRecord): String = if (record.reply.isNotBlank()) {
        "汇总回复：${record.reply}"
    } else {
        "汇总回复：暂无文字回复"
    }

    fun formatNotesSection(record: TaskRecord): String {
        if (record.notes.isEmpty()) return "小账本摘录：本次任务无摘录条目"
        return buildString {
            append("小账本摘录（").append(record.notes.size).append(" 条）：\n")
            record.notes.forEachIndexed { idx, entry ->
                if (idx > 0) append('\n')
                append(idx + 1).append(". ").append(entry)
            }
        }
    }

    fun formatForCopy(record: TaskRecord): String = listOf(
        formatMeta(record),
        formatReply(record),
        formatNotesSection(record),
    ).joinToString("\n")
}
