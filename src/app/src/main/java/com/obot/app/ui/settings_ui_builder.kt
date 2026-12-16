package com.obot.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.obot.app.R

internal object SettingsUiBuilder {
    const val TAG_ROW_ESP_CONN = "row_esp_conn"
    const val TAG_ROW_WAKE_WORD = "row_wake_word"
    const val TAG_ROW_POINTER_MODE = "row_pointer_mode"
    const val TAG_ROW_VOICE_SOURCE = "row_voice_source"
    const val TAG_ROW_FIRMWARE_OTA = "row_firmware_ota"
    const val TAG_ROW_MODEL_KEYS = "row_model_keys"
    const val TAG_ROW_EXECUTION_LIMIT = "row_execution_limit"
    const val TAG_ROW_STEP_TTS = "row_step_tts"
    const val TAG_ROW_RUN_SCOPE = "row_run_scope"
    const val TAG_ROW_STANDBY_CHECKUP = "row_standby_checkup"
    const val TAG_ROW_RUNTIME_LOG = "row_runtime_log"
    const val TAG_ROW_OPEN_API = "row_open_api"
    const val TAG_ROW_RISK_GUARD = "row_risk_guard"
    const val TAG_ROW_CLEAR_HISTORY = "row_clear_history"
    const val TAG_ROW_BACKUP = "row_backup"
    const val TAG_ROW_HARD_STOP = "row_hard_stop"
    const val TAG_WAKE_ITEM_PREFIX = "wake_item_"
    const val TAG_VLM_PROFILE_PREFIX = "vlm_profile_"
    const val TAG_VLM_EDIT_PREFIX = "vlm_edit_"

    @SuppressLint("SetTextI18n")
    fun renderVlmProfiles(
        context: Context,
        group: LinearLayout,
        profiles: List<com.obot.app.agent.VlmProfile>,
        activeId: String?,
        onActivate: (com.obot.app.agent.VlmProfile) -> Unit,
        onEdit: (com.obot.app.agent.VlmProfile) -> Unit,
    ) {
        group.removeAllViews()
        if (profiles.isEmpty()) {
            group.addView(
                TextView(context).apply {
                    text = "尚未添加视觉大模型。点击下方「新增模型配置」，保存前必须通过多模态看图测试。"
                    textSize = 13f
                    setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                    setPadding(dp(context, 15), dp(context, 12), dp(context, 15), dp(context, 12))
                }
            )
            return
        }
        profiles.forEachIndexed { index, profile ->
            val active = profile.id == activeId
            val row = LinearLayout(context).apply {
                tag = TAG_VLM_PROFILE_PREFIX + profile.id
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(context, 48)
                setPadding(dp(context, 15), dp(context, 9), dp(context, 12), dp(context, 9))
                isClickable = true
                isFocusable = true
                setOnClickListener { onActivate(profile) }
            }
            val labels = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            labels.addView(
                TextView(context).apply {
                    text = profile.displayName
                    textSize = 14.5f
                    setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                    if (active) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                }
            )
            labels.addView(
                TextView(context).apply {
                    text = "${profile.template.label} · ${profile.model}"
                    textSize = 11.5f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(ContextCompat.getColor(context, R.color.text_muted))
                }
            )
            row.addView(labels)
            if (active) {
                row.addView(
                    TextView(context).apply {
                        text = "✓ 使用中"
                        textSize = 11.5f
                        setTextColor(ContextCompat.getColor(context, R.color.brand_primary))
                        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    }
                )
            }
            row.addView(
                TextView(context).apply {
                    tag = TAG_VLM_EDIT_PREFIX + profile.id
                    text = "编辑"
                    textSize = 12.5f
                    setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                    setPadding(dp(context, 12), dp(context, 4), dp(context, 2), dp(context, 4))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        onEdit(profile)
                    }
                }
            )
            group.addView(row)
            if (index < profiles.lastIndex) {
                group.addView(buildInsetDivider(context))
            }
        }
    }


    fun bindThemeSegment(
        context: Context,
        activeMode: ThemeMode,
        btnSystem: TextView,
        btnLight: TextView,
        btnDark: TextView,
    ) {
        val pairs = listOf(
            ThemeMode.SYSTEM to btnSystem,
            ThemeMode.LIGHT to btnLight,
            ThemeMode.DARK to btnDark,
        )
        pairs.forEach { (mode, view) ->
            val selected = mode == activeMode
            view.background = if (selected) {
                ContextCompat.getDrawable(context, R.drawable.bg_seg_thumb)
            } else {
                null
            }
            view.setTextColor(
                ContextCompat.getColor(
                    context,
                    if (selected) R.color.text_primary else R.color.text_muted,
                )
            )
            view.typeface = Typeface.create(
                Typeface.DEFAULT,
                if (selected) Typeface.BOLD else Typeface.NORMAL,
            )
        }
    }

    fun addChevronRow(
        context: Context,
        group: LinearLayout,
        tagValue: String,
        label: String,
        valueText: String = "",
        valueColorRes: Int = R.color.text_muted,
        leadingDotColorRes: Int? = null,
        trailingDotColorRes: Int? = null,
        addBottomDivider: Boolean = true,
        onClick: () -> Unit,
    ) {
        val row = LinearLayout(context).apply {
            tag = tagValue
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(context, 44)
            setPadding(dp(context, 15), dp(context, 8), dp(context, 14), dp(context, 8))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        row.addView(
            TextView(context).apply {
                text = label
                textSize = 14.5f
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                )
            }
        )
        if (leadingDotColorRes != null) {
            row.addView(buildDot(context, leadingDotColorRes, marginEndDp = 6))
        }
        if (valueText.isNotEmpty()) {
            row.addView(
                TextView(context).apply {
                    text = valueText
                    textSize = 13.5f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    maxWidth = dp(context, 155)
                    setTextColor(ContextCompat.getColor(context, valueColorRes))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        marginEnd = dp(context, 6)
                    }
                }
            )
        }
        if (trailingDotColorRes != null) {
            row.addView(buildDot(context, trailingDotColorRes, marginEndDp = 6))
        }
        row.addView(
            ImageView(context).apply {
                setImageResource(R.drawable.ic_chevron_right)
                layoutParams = LinearLayout.LayoutParams(dp(context, 15), dp(context, 15))
            }
        )
        group.addView(row)
        if (addBottomDivider) {
            group.addView(buildInsetDivider(context))
        }
    }

    fun addSwitchRow(
        context: Context,
        group: LinearLayout,
        tagValue: String,
        label: String,
        checked: Boolean,
        addBottomDivider: Boolean = true,
        onToggle: () -> Unit,
    ) {
        val row = LinearLayout(context).apply {
            tag = tagValue
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(context, 44)
            setPadding(dp(context, 15), dp(context, 8), dp(context, 14), dp(context, 8))
            isClickable = true
            isFocusable = true
            setOnClickListener { onToggle() }
        }
        row.addView(
            TextView(context).apply {
                text = label
                textSize = 14.5f
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                )
            }
        )
        val track = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 999).toFloat()
                setColor(
                    ContextCompat.getColor(
                        context,
                        if (checked) R.color.brand_primary else R.color.switch_off,
                    )
                )
            }
            val pad = dp(context, 2)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(dp(context, 44), dp(context, 26))
        }
        val thumb = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
            layoutParams = FrameLayout.LayoutParams(
                dp(context, 22),
                dp(context, 22),
                if (checked) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.START or Gravity.CENTER_VERTICAL,
            )
        }
        track.addView(thumb)
        row.addView(track)
        group.addView(row)
        if (addBottomDivider) {
            group.addView(buildInsetDivider(context))
        }
    }

    @SuppressLint("SetTextI18n")
    fun renderWakeWordsPage(
        context: Context,
        listGroup: LinearLayout,
        connected: Boolean,
        words: List<String>,
        activeWord: String,
        catalogError: String?,
        micAbsent: Boolean = false,
        onSelectWord: (String) -> Unit,
        onOpenConnectSheet: () -> Unit,
    ) {
        listGroup.removeAllViews()
        if (!connected || micAbsent || words.isEmpty()) {
            val emptyBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(context, 16), dp(context, 16), dp(context, 16), dp(context, 16))
            }
            val msg = when {
                !connected -> "ESP32 外设尚未连接，连接后自动读取板载离线唤醒词清单。"
                micAbsent -> "当前装置无外接麦克风，板载离线唤醒词不可用；短按开发板 BOOT 键或点击主页/胶囊 🎙️ 使用手机麦短时收音。"
                !catalogError.isNullOrBlank() -> catalogError
                else -> "当前外设板载未检出可用唤醒词。"
            }
            emptyBox.addView(
                TextView(context).apply {
                    text = msg
                    textSize = 13.5f
                    setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                }
            )
            if (!connected) {
                emptyBox.addView(
                    TextView(context).apply {
                        text = "去连接外设"
                        textSize = 13f
                        setTextColor(Color.WHITE)
                        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dp(context, 8).toFloat()
                            setColor(ContextCompat.getColor(context, R.color.brand_primary))
                        }
                        setPadding(dp(context, 14), dp(context, 7), dp(context, 14), dp(context, 7))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            topMargin = dp(context, 12)
                        }
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { onOpenConnectSheet() }
                    }
                )
            }
            listGroup.addView(emptyBox)
            return
        }

        words.forEachIndexed { index, word ->
            val isSelected = word == activeWord
            val row = LinearLayout(context).apply {
                tag = TAG_WAKE_ITEM_PREFIX + word
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(context, 49)
                setPadding(dp(context, 15), dp(context, 10), dp(context, 15), dp(context, 10))
                isClickable = true
                isFocusable = true
                setOnClickListener { onSelectWord(word) }
            }
            row.addView(
                TextView(context).apply {
                    text = WakeWordLabels.displayName(word)
                    textSize = 14.5f
                    setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                    if (isSelected) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f,
                    )
                }
            )
            if (isSelected) {
                row.addView(
                    TextView(context).apply {
                        text = "✓"
                        textSize = 15f
                        setTextColor(ContextCompat.getColor(context, R.color.brand_primary))
                        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    }
                )
            }
            listGroup.addView(row)
            if (index < words.lastIndex) {
                listGroup.addView(buildInsetDivider(context))
            }
        }
    }

    private fun buildDot(context: Context, colorRes: Int, marginEndDp: Int): View =
        View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ContextCompat.getColor(context, colorRes))
            }
            layoutParams = LinearLayout.LayoutParams(dp(context, 7), dp(context, 7)).apply {
                marginEnd = dp(context, marginEndDp)
            }
        }

    private fun buildInsetDivider(context: Context): View =
        View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.app_divider))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                1,
            ).apply {
                marginStart = dp(context, 15)
            }
        }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
}
