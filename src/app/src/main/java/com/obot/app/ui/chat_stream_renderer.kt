package com.obot.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.obot.app.R
import com.obot.app.agent.AgentScopeMode
import com.obot.app.agent.CapsulePhase
import com.obot.app.agent.LiveSessionState
import com.obot.app.agent.LocalAgentRuntime
import com.obot.app.agent.RiskHandoffKind
import com.obot.app.agent.TaskRecord
import com.obot.app.agent.TaskSummaryFormatter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal object ChatStreamRenderer {
    const val TAG_ALERT_ROW_PREFIX = "alert_row_"
    const val TAG_ALERT_FIX_PREFIX = "alert_fix_"
    const val TAG_COPY_BTN_PREFIX = "copy_record_"
    const val TAG_STOP_SPEAKING_BTN = "chat_stop_speaking_btn"
    const val TAG_RESUME_HANDOFF_BTN = "chat_resume_handoff_btn"
    const val TAG_RETURN_APP_BTN = "chat_return_app_btn"
    const val TAG_RESUME_STOP_BTN = "chat_resume_stop_btn"
    const val TAG_DISMISS_SESSION_BTN = "chat_dismiss_session_btn"
    const val TAG_SUGGESTION_PREFIX = "suggestion_chip_"

    private val TIME_ONLY_FMT = DateTimeFormatter.ofPattern("HH:mm")
    private val DATE_TIME_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm")

    @SuppressLint("SetTextI18n")
    fun renderAlertStack(
        context: Context,
        container: LinearLayout,
        report: CheckupReport,
        highlightedItemId: String?,
        onFixClick: (CheckupItem) -> Unit,
        onRowTap: (CheckupItem) -> Unit,
    ) {
        container.removeAllViews()
        val abnormalItems = report.items.filter { !it.ready && it.fixAction != QuickFixAction.NONE }
        if (abnormalItems.isEmpty()) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE

        // 按核心模块去重合并展示，保持顶栏下方轻量紧凑
        val shownLights = LinkedHashSet<ReadinessLightId>()
        val conciseAlerts = abnormalItems.filter { item ->
            item.id == highlightedItemId || shownLights.add(item.light)
        }.take(4)

        val bgColor = ContextCompat.getColor(context, R.color.alert_bg)
        val borderColor = ContextCompat.getColor(context, R.color.alert_border)
        val textColor = ContextCompat.getColor(context, R.color.alert_text)
        val amberBg = ContextCompat.getColor(context, R.color.amber_accent)
        val amberFg = ContextCompat.getColor(context, R.color.amber_button_text)

        conciseAlerts.forEach { item ->
            val isSpotlit = item.id == highlightedItemId
            val rowWrap = LinearLayout(context).apply {
                tag = TAG_ALERT_ROW_PREFIX + item.id
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(bgColor)
                setOnClickListener { onRowTap(item) }
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(context, 14), dp(context, 8), dp(context, 12), dp(context, 8))
            }
            val tvMsg = TextView(context).apply {
                text = conciseAlertText(item, expanded = isSpotlit)
                textSize = 12.5f
                maxLines = if (isSpotlit) 3 else 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(textColor)
                if (isSpotlit) setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                ).apply {
                    marginEnd = dp(context, 10)
                }
            }
            row.addView(tvMsg)

            if (item.fixLabel.isNotBlank()) {
                val btnFix = TextView(context).apply {
                    tag = TAG_ALERT_FIX_PREFIX + item.id
                    text = conciseFixLabel(item)
                    textSize = 11.5f
                    setTextColor(amberFg)
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(context, 6).toFloat()
                        setColor(amberBg)
                    }
                    setPadding(dp(context, 10), dp(context, 4), dp(context, 10), dp(context, 4))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onFixClick(item) }
                }
                row.addView(btnFix)
            }
            rowWrap.addView(row)
            rowWrap.addView(
                View(context).apply {
                    setBackgroundColor(borderColor)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        1,
                    )
                }
            )
            container.addView(rowWrap)
        }
    }

    @SuppressLint("SetTextI18n")
    fun renderChatStream(
        context: Context,
        container: LinearLayout,
        records: List<TaskRecord>,
        liveSession: LiveSessionState,
        activeWakeWord: String,
        copiedRecordId: String?,
        scopeMode: AgentScopeMode = AgentScopeMode.DAILY,
        onCopyRecord: (TaskRecord) -> Unit,
        onQuickSuggestion: (String) -> Unit,
        onResumeHandoff: () -> Unit,
        onResumeStop: () -> Unit = {},
        onReturnToApp: () -> Unit = {},
        onDismissSession: () -> Unit = {},
        onStopSpeaking: () -> Unit = {},
    ) {
        container.removeAllViews()
        val ordered = records.sortedBy { it.createdAtMs }

        if (ordered.isEmpty() && liveSession.phase == CapsulePhase.HIDDEN) {
            renderWelcomeEmptyState(context, container, activeWakeWord, scopeMode, onQuickSuggestion)
            return
        }

        var lastTimeMs = 0L
        ordered.forEachIndexed { idx, record ->
            if (idx == 0 || record.createdAtMs - lastTimeMs >= 5 * 60_000L) {
                container.addView(buildTimeHeader(context, formatTimestamp(record.createdAtMs), idx > 0))
                lastTimeMs = record.createdAtMs
            }
            container.addView(
                buildUserMessageRow(
                    context = context,
                    text = record.goal,
                    source = record.source,
                    wakeWord = record.wakeWord.ifBlank { activeWakeWord },
                )
            )
            if (record.status == LocalAgentRuntime.STATUS_ASK_USER && record.notes.isEmpty()) {
                container.addView(
                    buildBotTextRow(
                        context = context,
                        text = record.reply.ifBlank { "请确认下一步操作" },
                    )
                )
            } else if (
                record.status == LocalAgentRuntime.STATUS_FINISHED &&
                record.steps == 0 &&
                record.notes.isEmpty()
            ) {
                container.addView(
                    buildBotTextRow(
                        context = context,
                        text = record.reply.ifBlank { "好的，有什么需要我帮忙的随时说。" },
                        onLongClick = { onCopyRecord(record) },
                    )
                )
            } else {
                container.addView(
                    buildBotTaskCardRow(
                        context = context,
                        record = record,
                        isCopied = record.id == copiedRecordId,
                        onCopy = { onCopyRecord(record) },
                    )
                )
            }
        }

        when (liveSession.phase) {
            CapsulePhase.RUNNING -> {
                container.addView(
                    buildUserMessageRow(
                        context = context,
                        text = liveSession.displayGoal.ifBlank { liveSession.activeGoal },
                        source = liveSession.source,
                        wakeWord = liveSession.wakeWord.ifBlank { activeWakeWord },
                    )
                )
                container.addView(buildLiveRunningCardRow(context, liveSession))
            }
            CapsulePhase.SPEAKING -> {
                if (ordered.isEmpty()) {
                    val text = liveSession.speakingText.ifBlank { liveSession.stepText }
                    if (text.isNotBlank()) {
                        container.addView(buildBotTextRow(context, text))
                    }
                }
            }
            CapsulePhase.ASKING -> {
                val hint = when {
                    liveSession.speaking -> "🔊 正在语音播报提问，也可随时点击停止播报或直接打字回复"
                    liveSession.voiceListening -> "🎙️ 外设麦克风免唤醒收听中，也可直接在下方输入框打字回复"
                    else -> "请在下方输入框打字回复，或点击左下角麦克风通过外设回答"
                }
                container.addView(buildSystemHintPill(context, hint))
            }
            CapsulePhase.HANDOFF -> {
                val handoffKind = liveSession.effectiveHandoffKind()
                container.addView(
                    buildSessionActionBar(
                        context = context,
                        primaryLabel = "我已处理，继续",
                        primaryTag = TAG_RESUME_HANDOFF_BTN,
                        primaryBgRes = when (handoffKind) {
                            RiskHandoffKind.SAFETY -> R.color.danger_accent
                            RiskHandoffKind.SELF_APP -> R.color.self_app_accent
                            else -> R.color.amber_accent
                        },
                        primaryFgRes = when (handoffKind) {
                            RiskHandoffKind.SAFETY, RiskHandoffKind.SELF_APP -> android.R.color.white
                            else -> R.color.amber_button_text
                        },
                        onPrimary = onResumeHandoff,
                        secondaryLabel = "返回欧宝",
                        secondaryTag = TAG_RETURN_APP_BTN,
                        onSecondary = onReturnToApp,
                        dismissLabel = "收起",
                        onDismiss = onDismissSession,
                    )
                )
            }
            CapsulePhase.STOPPED -> {
                container.addView(
                    buildSessionActionBar(
                        context = context,
                        primaryLabel = "继续执行",
                        primaryTag = TAG_RESUME_STOP_BTN,
                        primaryBgRes = R.color.brand_primary,
                        primaryFgRes = android.R.color.white,
                        onPrimary = onResumeStop,
                        onDismiss = onDismissSession,
                    )
                )
            }
            CapsulePhase.HIDDEN -> Unit
        }

        if (liveSession.phase == CapsulePhase.SPEAKING || liveSession.speaking) {
            container.addView(buildSpeakingInterruptBar(context, onStopSpeaking))
        }
    }

    private fun buildSpeakingInterruptBar(
        context: Context,
        onStopSpeaking: () -> Unit,
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(context, 2)
                bottomMargin = dp(context, 8)
            }
        }
        row.addView(
            TextView(context).apply {
                tag = TAG_STOP_SPEAKING_BTN
                text = "🔊 停止语音播报"
                textSize = 12f
                setTextColor(Color.WHITE)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(context, 999).toFloat()
                    setColor(ContextCompat.getColor(context, R.color.danger_accent))
                }
                setPadding(dp(context, 14), dp(context, 7), dp(context, 14), dp(context, 7))
                isClickable = true
                isFocusable = true
                setOnClickListener { onStopSpeaking() }
            }
        )
        return row
    }

    private fun renderWelcomeEmptyState(
        context: Context,
        container: LinearLayout,
        activeWakeWord: String,
        scopeMode: AgentScopeMode,
        onQuickSuggestion: (String) -> Unit,
    ) {
        container.addView(buildTimeHeader(context, "就绪待命", addTopSpacing = false))
        val wakeHint = activeWakeWord
            .takeIf { it.isNotBlank() }
            ?.let { "“${WakeWordLabels.displayName(it)}”" }
            ?: "唤醒词"
        val welcome = "你好，我是欧宝。你可以直接打字发任务，或对外置 ESP32 麦克风喊${wakeHint}让我切到目标应用替你点按操作；遇到支付、转账或密码框时我会立即停手转交给你。"
        container.addView(buildBotTextRow(context, welcome))

        val chipsWrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(context, 42)
                topMargin = dp(context, 8)
            }
        }
        val suggestions = if (scopeMode == AgentScopeMode.DEV_TEST) {
            listOf(
                "打开欧宝测试列表页并滑到底部",
                "打开欧宝测试表单页填写姓名 Alice",
            )
        } else {
            listOf(
                "对比美团和京东秒送的生椰拿铁到手价，别下单",
                "打开设置查看存储空间使用情况",
                "帮我看一下当前屏幕重点信息并汇总",
            )
        }
        suggestions.forEachIndexed { idx, prompt ->
            val chip = TextView(context).apply {
                tag = TAG_SUGGESTION_PREFIX + idx
                text = "✦ $prompt"
                textSize = 12.5f
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(context, 999).toFloat()
                    setColor(ContextCompat.getColor(context, R.color.app_surface))
                    setStroke(1, ContextCompat.getColor(context, R.color.app_divider))
                }
                setPadding(dp(context, 12), dp(context, 6), dp(context, 12), dp(context, 6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (idx > 0) topMargin = dp(context, 6)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener { onQuickSuggestion(prompt) }
            }
            chipsWrap.addView(chip)
        }
        container.addView(chipsWrap)
    }

    private fun buildTimeHeader(context: Context, label: String, addTopSpacing: Boolean): TextView =
        TextView(context).apply {
            text = label
            textSize = 11f
            setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(context, if (addTopSpacing) 10 else 2)
                bottomMargin = dp(context, 8)
            }
        }

    private fun buildUserMessageRow(
        context: Context,
        text: String,
        source: String,
        wakeWord: String,
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.TOP
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(context, 12)
            }
        }

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply {
                marginStart = dp(context, 52)
                marginEnd = dp(context, 4)
            }
        }

        val r = dp(context, 12).toFloat()
        val rSharp = dp(context, 4).toFloat()
        val bubble = TextView(context).apply {
            this.text = text
            textSize = 14f
            setLineSpacing(0f, 1.25f)
            setTextColor(ContextCompat.getColor(context, R.color.user_bubble_text))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(r, r, rSharp, rSharp, r, r, r, r)
                setColor(ContextCompat.getColor(context, R.color.user_bubble))
            }
            setPadding(dp(context, 13), dp(context, 9), dp(context, 13), dp(context, 9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.END
            }
        }
        col.addView(bubble)

        val displayWake = WakeWordLabels.displayName(wakeWord).ifBlank { "外设语音" }
        val srcLabel = if (source == TaskRecord.SOURCE_VOICE) {
            "🎙️ $displayWake"
        } else {
            "键盘输入"
        }
        val tvSource = TextView(context).apply {
            this.text = srcLabel
            textSize = 10f
            gravity = Gravity.END
            setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            setPadding(dp(context, 2), dp(context, 3), dp(context, 2), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.END
            }
        }
        col.addView(tvSource)

        row.addView(col)
        return row
    }

    private fun buildBotTextRow(
        context: Context,
        text: String,
        onLongClick: (() -> Unit)? = null,
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START or Gravity.TOP
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(context, 12)
            }
        }
        row.addView(buildAvatar(context, "欧", R.color.avatar_bot_bg))

        val r = dp(context, 10).toFloat()
        val rSharp = dp(context, 3).toFloat()
        val bubble = TextView(context).apply {
            this.text = text
            textSize = 14f
            setLineSpacing(0f, 1.3f)
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(rSharp, rSharp, r, r, r, r, r, r)
                setColor(ContextCompat.getColor(context, R.color.bot_bubble))
                setStroke(1, ContextCompat.getColor(context, R.color.app_divider))
            }
            setPadding(dp(context, 12), dp(context, 9), dp(context, 12), dp(context, 9))
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply {
                marginStart = dp(context, 8)
                marginEnd = dp(context, 20)
            }
            if (onLongClick != null) {
                isLongClickable = true
                setOnLongClickListener {
                    onLongClick()
                    true
                }
            }
        }
        row.addView(bubble)
        return row
    }

    @SuppressLint("SetTextI18n")
    private fun buildBotTaskCardRow(
        context: Context,
        record: TaskRecord,
        isCopied: Boolean,
        onCopy: () -> Unit,
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START or Gravity.TOP
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(context, 12)
            }
        }
        row.addView(buildAvatar(context, "欧", R.color.avatar_bot_bg))

        val variant = classifyVariant(record)
        val accentColor = when (variant) {
            CardVariant.READY -> ContextCompat.getColor(context, R.color.brand_emerald)
            CardVariant.AMBER -> ContextCompat.getColor(context, R.color.amber_accent)
            CardVariant.RED -> ContextCompat.getColor(context, R.color.danger_accent)
            CardVariant.SELF_APP -> ContextCompat.getColor(context, R.color.self_app_accent)
        }

        val outerCard = FrameLayout(context).apply {
            background = buildTaskCardBackground(
                radiusPx = dp(context, 12).toFloat(),
                fillColor = ContextCompat.getColor(context, R.color.app_surface),
                borderColor = ContextCompat.getColor(context, R.color.app_divider),
                leftStripeColor = if (variant != CardVariant.READY) accentColor else null,
                leftStripeWidthPx = dp(context, 3).toFloat(),
            )
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply {
                marginStart = dp(context, 8)
                marginEnd = dp(context, 12)
            }
        }

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val startPad = dp(context, if (variant != CardVariant.READY) 15 else 13)
            setPadding(startPad, dp(context, 11), dp(context, 13), dp(context, 11))
        }

        // 1) Top status + steps/progress meta
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tvStatus = TextView(context).apply {
            text = friendlyCardStatus(record)
            textSize = 11.5f
            setTextColor(accentColor)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }
        val metaText = buildString {
            append(record.steps).append(" 步")
            record.noteProgress?.takeIf { it.isNotBlank() }?.let {
                append(" · ").append(it)
            }
        }
        val tvMeta = TextView(context).apply {
            text = metaText
            textSize = 11f
            setTextColor(ContextCompat.getColor(context, R.color.text_muted))
        }
        topRow.addView(tvStatus)
        topRow.addView(tvMeta)
        content.addView(topRow)

        // 2) Main Title / Reply
        val mainTitle = when {
            record.reply.isNotBlank() -> record.reply
            record.status == LocalAgentRuntime.STATUS_BLOCKED_RISK -> when (recordHandoffKind(record)) {
                RiskHandoffKind.SAFETY -> "${record.goal} · 安全风险已停手"
                RiskHandoffKind.SELF_APP -> "${record.goal} · 自身界面已停手"
                RiskHandoffKind.CONFIRM -> "${record.goal} · 待本人确认"
            }
            record.status == LocalAgentRuntime.STATUS_STOPPED -> "${record.goal} · 已停止中止"
            else -> record.goal
        }
        val tvTitle = TextView(context).apply {
            text = mainTitle
            textSize = 13.5f
            setLineSpacing(0f, 1.25f)
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(context, 6)
            }
        }
        content.addView(tvTitle)

        // 3) Notebook / Comparison List Box
        if (record.notes.isNotEmpty()) {
            content.addView(buildNotebookBox(context, record.notes))
        }

        // 4) Risk / Stop Detail Note
        val noteDetail = buildCardNoteDetail(record)
        if (noteDetail != null) {
            val tvNote = TextView(context).apply {
                text = noteDetail
                textSize = 12f
                setLineSpacing(0f, 1.3f)
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(context, 6)
                }
            }
            content.addView(tvNote)
        }

        // 5) Copy Button Row (only on finished cards or cards with notebook excerpts)
        if (record.status == LocalAgentRuntime.STATUS_FINISHED || record.notes.isNotEmpty()) {
            val btnCopy = TextView(context).apply {
                tag = TAG_COPY_BTN_PREFIX + record.id
                text = if (isCopied) "已复制" else "复制"
                textSize = 11.5f
                setTextColor(
                    ContextCompat.getColor(
                        context,
                        if (isCopied) R.color.brand_emerald else R.color.text_primary,
                    )
                )
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(context, 6).toFloat()
                    setColor(ContextCompat.getColor(context, R.color.compare_bg))
                }
                setPadding(dp(context, 10), dp(context, 4), dp(context, 10), dp(context, 4))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    gravity = Gravity.END
                    topMargin = dp(context, 8)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener { onCopy() }
            }
            content.addView(btnCopy)
        }

        outerCard.addView(content)
        row.addView(outerCard)
        return row
    }

    @SuppressLint("SetTextI18n")
    private fun buildLiveRunningCardRow(context: Context, session: LiveSessionState): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START or Gravity.TOP
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(context, 12)
            }
        }
        row.addView(buildAvatar(context, "欧", R.color.avatar_bot_bg))

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 12).toFloat()
                setColor(ContextCompat.getColor(context, R.color.app_surface))
                setStroke(1, ContextCompat.getColor(context, R.color.brand_emerald))
            }
            setPadding(dp(context, 13), dp(context, 10), dp(context, 13), dp(context, 10))
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply {
                marginStart = dp(context, 8)
                marginEnd = dp(context, 12)
            }
        }

        val top = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(
            TextView(context).apply {
                text = "● 正在执行"
                textSize = 11.5f
                setTextColor(ContextCompat.getColor(context, R.color.brand_emerald))
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        top.addView(
            TextView(context).apply {
                text = buildString {
                    append("已走 ").append(session.stepsCompleted).append(" 步")
                    session.liveProgress?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
                }
                textSize = 11f
                setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            }
        )
        card.addView(top)

        card.addView(
            TextView(context).apply {
                text = session.stepText.ifBlank { "正在读取当前屏幕并规划鼠标动作…" }
                textSize = 13f
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(context, 5)
                }
            }
        )
        if (session.liveNotes.isNotEmpty()) {
            card.addView(buildNotebookBox(context, session.liveNotes))
        }
        row.addView(card)
        return row
    }

    private fun buildNotebookBox(context: Context, notes: List<String>): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 8).toFloat()
                setColor(ContextCompat.getColor(context, R.color.compare_bg))
            }
            setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(context, 8)
            }
        }
        notes.forEachIndexed { idx, entry ->
            val highlight = entry.contains("最低") || entry.contains("免运") || entry.contains("最优")
            val splitPair = splitKeyValueNote(entry)
            if (splitPair != null) {
                val itemRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        if (idx > 0) topMargin = dp(context, 5)
                    }
                }
                val rowColor = ContextCompat.getColor(
                    context,
                    if (highlight) R.color.brand_emerald else R.color.text_secondary,
                )
                itemRow.addView(
                    TextView(context).apply {
                        text = splitPair.first
                        textSize = 12.5f
                        setTextColor(rowColor)
                        if (highlight) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                        layoutParams = LinearLayout.LayoutParams(
                            0,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            1f,
                        )
                    }
                )
                itemRow.addView(
                    TextView(context).apply {
                        text = splitPair.second
                        textSize = 12.5f
                        setTextColor(rowColor)
                        if (highlight) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    }
                )
                box.addView(itemRow)
            } else {
                box.addView(
                    TextView(context).apply {
                        text = "${idx + 1}. $entry"
                        textSize = 12.5f
                        setTextColor(
                            ContextCompat.getColor(
                                context,
                                if (highlight) R.color.brand_emerald else R.color.text_secondary,
                            )
                        )
                        if (highlight) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            if (idx > 0) topMargin = dp(context, 5)
                        }
                    }
                )
            }
        }
        return box
    }

    private fun buildSystemHintPill(context: Context, text: String): View =
        TextView(context).apply {
            this.text = text
            textSize = 11.5f
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 999).toFloat()
                setColor(ContextCompat.getColor(context, R.color.compare_bg))
            }
            setPadding(dp(context, 12), dp(context, 5), dp(context, 12), dp(context, 5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(context, 2)
                bottomMargin = dp(context, 8)
            }
        }

    private fun buildSessionActionBar(
        context: Context,
        primaryLabel: String,
        primaryTag: String,
        primaryBgRes: Int,
        primaryFgRes: Int,
        onPrimary: () -> Unit,
        secondaryLabel: String? = null,
        secondaryTag: String? = null,
        onSecondary: () -> Unit = {},
        dismissLabel: String = "结束本次任务",
        onDismiss: () -> Unit,
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(context, 2)
                bottomMargin = dp(context, 8)
            }
        }
        row.addView(
            TextView(context).apply {
                tag = primaryTag
                text = primaryLabel
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, primaryFgRes))
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(context, 999).toFloat()
                    setColor(ContextCompat.getColor(context, primaryBgRes))
                }
                setPadding(dp(context, 14), dp(context, 7), dp(context, 14), dp(context, 7))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginEnd = dp(context, 8)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener { onPrimary() }
            }
        )
        if (secondaryLabel != null && secondaryTag != null) {
            row.addView(
                TextView(context).apply {
                    tag = secondaryTag
                    text = secondaryLabel
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(context, 999).toFloat()
                        setColor(ContextCompat.getColor(context, R.color.compare_bg))
                    }
                    setPadding(dp(context, 12), dp(context, 7), dp(context, 12), dp(context, 7))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        marginEnd = dp(context, 8)
                    }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onSecondary() }
                }
            )
        }
        row.addView(
            TextView(context).apply {
                tag = TAG_DISMISS_SESSION_BTN
                text = dismissLabel
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(context, 999).toFloat()
                    setColor(ContextCompat.getColor(context, R.color.compare_bg))
                }
                setPadding(dp(context, 12), dp(context, 7), dp(context, 12), dp(context, 7))
                isClickable = true
                isFocusable = true
                setOnClickListener { onDismiss() }
            }
        )
        return row
    }

    private fun buildAvatar(context: Context, ch: String, bgColorRes: Int): TextView =
        TextView(context).apply {
            text = ch
            textSize = 13f
            setTextColor(Color.WHITE)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 10).toFloat()
                setColor(ContextCompat.getColor(context, bgColorRes))
            }
            layoutParams = LinearLayout.LayoutParams(dp(context, 34), dp(context, 34))
        }

    private enum class CardVariant { READY, AMBER, RED, SELF_APP }

    private fun classifyVariant(record: TaskRecord): CardVariant = when (record.status) {
        LocalAgentRuntime.STATUS_FINISHED -> CardVariant.READY
        LocalAgentRuntime.STATUS_BLOCKED_RISK -> when (recordHandoffKind(record)) {
            RiskHandoffKind.SAFETY -> CardVariant.RED
            RiskHandoffKind.CONFIRM -> CardVariant.AMBER
            RiskHandoffKind.SELF_APP -> CardVariant.SELF_APP
        }
        LocalAgentRuntime.STATUS_ASK_USER, LocalAgentRuntime.STATUS_FINISHED_PARTIAL -> CardVariant.AMBER
        else -> CardVariant.RED
    }

    private fun friendlyCardStatus(record: TaskRecord): String = when {
        record.status == LocalAgentRuntime.STATUS_FINISHED && record.notes.size >= 2 -> "汇总完成"
        record.status == LocalAgentRuntime.STATUS_ASK_USER -> "待你回答"
        record.status == LocalAgentRuntime.STATUS_BLOCKED_RISK -> when (recordHandoffKind(record)) {
            RiskHandoffKind.SAFETY -> "安全风险已停手"
            RiskHandoffKind.SELF_APP -> "自身界面已停手"
            RiskHandoffKind.CONFIRM -> "待本人确认"
        }
        else -> TaskSummaryFormatter.statusLabel(record.status)
    }

    private fun buildCardNoteDetail(record: TaskRecord): String? = when (record.status) {
        LocalAgentRuntime.STATUS_BLOCKED_RISK -> {
            val reason = record.blockedReason.ifBlank { "当前页面需要本人确认" }
            // 历史卡只可执行复制等卡内操作，不得指向仅存在于实时 HANDOFF 会话条的「我已处理，继续」按钮。
            when (recordHandoffKind(record)) {
                RiskHandoffKind.SAFETY ->
                    "安全风险：$reason。为保护你的账户与隐私，已立即停止操作并转交你本人处理。"
                RiskHandoffKind.SELF_APP ->
                    "当前环节：$reason。切换到目标应用后，回到欧宝重新发起任务，我会核对当前页面并完成收尾。"
                RiskHandoffKind.CONFIRM ->
                    "当前环节：$reason。完成当前页面操作后，回到欧宝重新发起任务，我会核对当前页面并完成收尾。"
            }
        }
        LocalAgentRuntime.STATUS_STOPPED -> "已手动停止并立即释放外设鼠标。"
        LocalAgentRuntime.STATUS_FINISHED -> null
        else -> record.blockedReason.takeIf { it.isNotBlank() }
    }

    private fun recordHandoffKind(record: TaskRecord): RiskHandoffKind =
        record.handoffKind ?: RiskHandoffKind.inferFromText(
            listOf(record.reply, record.blockedReason).joinToString(" "),
        )

    private fun splitKeyValueNote(entry: String): Pair<String, String>? {
        for (sep in listOf("：", ":")) {
            val idx = entry.indexOf(sep)
            if (idx in 1 until entry.length - 1) {
                return entry.substring(0, idx).trim() to entry.substring(idx + 1).trim()
            }
        }
        val yenIdx = entry.indexOf('¥')
        if (yenIdx > 1) {
            val left = entry.substring(0, yenIdx).trim()
            val right = entry.substring(yenIdx).trim()
            if (left.isNotEmpty() && right.isNotEmpty()) return left to right
        }
        return null
    }

    private fun conciseAlertText(item: CheckupItem, expanded: Boolean): String {
        if (expanded) return "${item.title}：${item.reason}"
        return when (item.id) {
            "accessibility" -> "无障碍看屏未开启"
            "notifications" -> "待命与停止通知未开启"
            "bluetooth_permission" -> "蓝牙附近设备权限未开启"
            "peripheral_link" -> when {
                item.reason.contains("输入通道未就绪") -> "ESP32 蓝牙输入通道未就绪"
                item.reason.contains("配对窗开放中") -> item.reason
                item.reason.contains("外设未绑定") -> "ESP32 未绑定，请通电后完成蓝牙配对"
                else -> "ESP32 外设未连接"
            }
            "vlm_config" -> "多模态大模型未配置"
            "storage" -> "本机加密存储异常，请恢复备份"
            "asr_and_wake" -> if (item.reason.contains("离线语音模型")) "离线语音模型未就绪" else item.title
            "offline_tts" -> "系统离线中文语音包待就绪"
            else -> item.title
        }
    }

    private fun conciseFixLabel(item: CheckupItem): String = when (item.fixAction) {
        QuickFixAction.SELF_HEAL_ACCESSIBILITY -> "一键恢复"
        QuickFixAction.OPEN_ACCESSIBILITY_SETTINGS -> "去开启"
        QuickFixAction.REQUEST_NOTIFICATION_PERMISSION -> "允许通知"
        QuickFixAction.OPEN_NOTIFICATION_SETTINGS -> "去开启"
        QuickFixAction.REQUEST_BLUETOOTH_PERMISSION -> "去授权"
        QuickFixAction.REQUEST_RECORD_PERMISSION -> "允许麦克风"
        QuickFixAction.RECONNECT_PERIPHERAL -> if (item.reason.contains("输入通道未就绪")) "恢复输入" else "重连"
        QuickFixAction.OPEN_BLUETOOTH_SETTINGS -> "去配对"
        QuickFixAction.OPEN_LOCATION_SETTINGS -> "去开启定位"
        QuickFixAction.OPEN_BATTERY_OPTIMIZATION_SETTINGS -> "加白名单"
        QuickFixAction.TEST_OFFLINE_TTS -> "试播"
        QuickFixAction.OPEN_TTS_SETTINGS -> "去设置"
        QuickFixAction.OPEN_AGENT_SETTINGS -> "去配置"
        QuickFixAction.RESTORE_BACKUP_IN_SETTINGS -> "去恢复"
        QuickFixAction.NONE -> ""
    }

    private fun formatTimestamp(epochMs: Long): String {
        if (epochMs <= 0L) return "刚刚"
        return runCatching {
            val zone = ZoneId.systemDefault()
            val dt = Instant.ofEpochMilli(epochMs).atZone(zone)
            val today = LocalDate.now(zone)
            when (dt.toLocalDate()) {
                today -> dt.format(TIME_ONLY_FMT)
                today.minusDays(1) -> "昨天 ${dt.format(TIME_ONLY_FMT)}"
                else -> dt.format(DATE_TIME_FMT)
            }
        }.getOrDefault("刚刚")
    }

    private fun buildTaskCardBackground(
        radiusPx: Float,
        fillColor: Int,
        borderColor: Int,
        leftStripeColor: Int?,
        leftStripeWidthPx: Float,
    ): Drawable = object : Drawable() {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = fillColor
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f
            color = borderColor
        }
        private val stripePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = leftStripeColor ?: Color.TRANSPARENT
        }
        private val rect = RectF()
        private val clipPath = Path()

        override fun draw(canvas: Canvas) {
            rect.set(bounds)
            if (rect.isEmpty) return
            canvas.drawRoundRect(rect, radiusPx, radiusPx, fillPaint)
            if (leftStripeColor != null) {
                clipPath.reset()
                clipPath.addRoundRect(rect, radiusPx, radiusPx, Path.Direction.CW)
                val save = canvas.save()
                canvas.clipPath(clipPath)
                canvas.drawRect(rect.left, rect.top, rect.left + leftStripeWidthPx, rect.bottom, stripePaint)
                canvas.restoreToCount(save)
            }
            rect.inset(0.5f, 0.5f)
            canvas.drawRoundRect(rect, radiusPx, radiusPx, borderPaint)
        }

        override fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
            borderPaint.alpha = alpha
            stripePaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fillPaint.colorFilter = colorFilter
            borderPaint.colorFilter = colorFilter
            stripePaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
}
