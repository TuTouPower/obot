package com.obot.app.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.obot.app.agent.AndroidKeystoreSecretStore
import com.obot.app.agent.CapsulePhase
import com.obot.app.agent.LiveSessionState
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.RiskHandoffKind
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

internal data class CapsuleActions(
    val onHardStop: () -> Unit,
    val onStopSpeaking: () -> Unit = {},
    val onResumeAfterStop: () -> Unit,
    val onCompleteHandoff: () -> Unit,
    val onReturnToApp: () -> Unit,
    val onRetryVoiceAnswer: () -> Unit = {},
    val onDismiss: () -> Unit = {},
)

/**
 * 构建跨应用迷你边缘悬浮胶囊视图：
 * 严格遵循包裹测量（绝不在 WRAP_CONTENT 纵向容器内使用 MATCH_PARENT 子控件），
 * 支持「执行中急停」「语音播报中随时停止」「追问收音/原位重听」「高风险停手接管与一键收起」「已停止」五态。
 */
internal object EdgeCapsuleViewBuilder {
    const val TAG_MAIN_TEXT = "capsule_main_text"
    const val TAG_STOP_BTN = "capsule_stop_btn"
    const val TAG_STOP_SPEAKING_BTN = "capsule_stop_speaking_btn"
    const val TAG_RESUME_BTN = "capsule_resume_btn"
    const val TAG_HANDOFF_DONE_BTN = "capsule_handoff_done_btn"
    const val TAG_RETURN_APP_BTN = "capsule_return_app_btn"
    const val TAG_VOICE_ANSWER_BTN = "capsule_voice_answer_btn"
    const val TAG_DISMISS_BTN = "capsule_dismiss_btn"

    fun createAndBind(
        context: Context,
        state: LiveSessionState,
        actions: CapsuleActions,
    ): View {
        val container = FrameLayout(context)
        bindInto(container, state, actions)
        return container
    }

    @SuppressLint("SetTextI18n")
    fun bindInto(
        container: FrameLayout,
        state: LiveSessionState,
        actions: CapsuleActions,
    ) {
        val context = container.context
        container.removeAllViews()
        if (state.phase == CapsulePhase.HIDDEN) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE

        val handoffKind = if (state.phase == CapsulePhase.HANDOFF) state.effectiveHandoffKind() else null
        val borderColor = when (state.phase) {
            CapsulePhase.SPEAKING -> Color.parseColor("#8010B981")
            CapsulePhase.ASKING -> Color.parseColor("#A606B6D4")
            CapsulePhase.HANDOFF -> when (handoffKind) {
                RiskHandoffKind.SAFETY -> Color.parseColor("#EF4444")
                RiskHandoffKind.SELF_APP -> Color.parseColor("#8B5CF6")
                else -> Color.parseColor("#F59E0B")
            }
            else -> Color.parseColor("#2EFFFFFF")
        }
        val strokeWidthPx = dp(context, if (state.phase == CapsulePhase.HANDOFF) 2 else 1)
        val cardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, 18).toFloat()
            setColor(Color.parseColor("#F212141A"))
            setStroke(strokeWidthPx, borderColor)
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            setPadding(dp(context, 10), dp(context, 7), dp(context, 8), dp(context, 7))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val mainRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val dotColor = when (state.phase) {
            CapsulePhase.RUNNING, CapsulePhase.SPEAKING -> Color.parseColor("#10B981")
            CapsulePhase.ASKING -> Color.parseColor("#22D3EE")
            CapsulePhase.STOPPED -> Color.parseColor("#9CA3AF")
            CapsulePhase.HANDOFF -> when (handoffKind) {
                RiskHandoffKind.SAFETY -> Color.parseColor("#EF4444")
                RiskHandoffKind.SELF_APP -> Color.parseColor("#8B5CF6")
                else -> Color.parseColor("#F59E0B")
            }
            CapsulePhase.HIDDEN -> Color.TRANSPARENT
        }
        mainRow.addView(
            View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(dotColor)
                }
                layoutParams = LinearLayout.LayoutParams(dp(context, 7), dp(context, 7)).apply {
                    marginEnd = dp(context, 7)
                }
            }
        )

        val titleText = buildMainTitleText(state)
        val titleColor = when (state.phase) {
            CapsulePhase.SPEAKING -> Color.parseColor("#A7F3D0")
            CapsulePhase.ASKING -> Color.parseColor("#67E8F9")
            CapsulePhase.HANDOFF -> when (handoffKind) {
                RiskHandoffKind.SAFETY -> Color.parseColor("#FCA5A5")
                RiskHandoffKind.SELF_APP -> Color.parseColor("#C4B5FD")
                else -> Color.parseColor("#FDE68A")
            }
            else -> Color.parseColor("#F8FAFC")
        }
        val titleMaxWidthDp = when (state.phase) {
            CapsulePhase.SPEAKING -> 144
            CapsulePhase.HANDOFF -> 190
            else -> 172
        }
        val tvMain = TextView(context).apply {
            tag = TAG_MAIN_TEXT
            text = titleText
            textSize = 12f
            maxWidth = dp(context, titleMaxWidthDp)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(titleColor)
            typeface = Typeface.create(
                Typeface.DEFAULT,
                if (state.phase == CapsulePhase.HANDOFF) Typeface.BOLD else Typeface.NORMAL,
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dp(context, 7)
            }
        }
        mainRow.addView(tvMain)

        when (state.phase) {
            CapsulePhase.RUNNING, CapsulePhase.ASKING -> {
                mainRow.addView(
                    pillButton(
                        context = context,
                        label = "停止",
                        bgColor = Color.parseColor("#EF4444"),
                        fgColor = Color.WHITE,
                        bold = true,
                        tagValue = TAG_STOP_BTN,
                        onClick = actions.onHardStop,
                    )
                )
            }
            CapsulePhase.SPEAKING -> {
                mainRow.addView(
                    pillButton(
                        context = context,
                        label = "停止播报",
                        bgColor = Color.parseColor("#EF4444"),
                        fgColor = Color.WHITE,
                        bold = true,
                        tagValue = TAG_STOP_SPEAKING_BTN,
                        onClick = actions.onStopSpeaking,
                    )
                )
            }
            CapsulePhase.HANDOFF -> {
                if (state.speaking) {
                    mainRow.addView(
                        pillButton(
                            context = context,
                            label = "停止播报",
                            bgColor = Color.parseColor("#EF4444"),
                            fgColor = Color.WHITE,
                            bold = true,
                            tagValue = TAG_STOP_SPEAKING_BTN,
                            onClick = actions.onStopSpeaking,
                        ).apply {
                            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(context, 5)
                        }
                    )
                }
                mainRow.addView(
                    pillButton(
                        context = context,
                        label = "收起",
                        bgColor = Color.parseColor("#24FFFFFF"),
                        fgColor = Color.parseColor("#CBD5E1"),
                        bold = false,
                        tagValue = TAG_DISMISS_BTN,
                        onClick = actions.onDismiss,
                    )
                )
            }
            CapsulePhase.STOPPED -> {
                mainRow.addView(
                    pillButton(
                        context = context,
                        label = "继续",
                        bgColor = Color.parseColor("#29FFFFFF"),
                        fgColor = Color.parseColor("#F8FAFC"),
                        bold = true,
                        tagValue = TAG_RESUME_BTN,
                        onClick = actions.onResumeAfterStop,
                    ).apply {
                        (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(context, 5)
                    }
                )
                mainRow.addView(
                    pillButton(
                        context = context,
                        label = "回欧宝",
                        bgColor = Color.parseColor("#29FFFFFF"),
                        fgColor = Color.parseColor("#F8FAFC"),
                        bold = false,
                        tagValue = TAG_RETURN_APP_BTN,
                        onClick = actions.onReturnToApp,
                    ).apply {
                        (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(context, 5)
                    }
                )
                mainRow.addView(
                    pillButton(
                        context = context,
                        label = "×",
                        bgColor = Color.parseColor("#1FFFFFFF"),
                        fgColor = Color.parseColor("#CBD5E1"),
                        bold = true,
                        tagValue = TAG_DISMISS_BTN,
                        onClick = actions.onDismiss,
                    )
                )
            }
            CapsulePhase.HIDDEN -> Unit
        }
        root.addView(mainRow)

        if (state.phase == CapsulePhase.SPEAKING ||
            state.phase == CapsulePhase.ASKING ||
            state.phase == CapsulePhase.HANDOFF
        ) {
            val subRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(context, 6)
                }
            }
            when (state.phase) {
                CapsulePhase.SPEAKING -> {
                    subRow.addView(
                        pillButton(
                            context = context,
                            label = "返回欧宝查看全文",
                            bgColor = Color.parseColor("#29FFFFFF"),
                            fgColor = Color.parseColor("#F8FAFC"),
                            bold = false,
                            tagValue = TAG_RETURN_APP_BTN,
                            onClick = actions.onReturnToApp,
                        )
                    )
                }
                CapsulePhase.HANDOFF -> {
                    subRow.addView(
                        pillButton(
                            context = context,
                            label = "我已处理，继续",
                            bgColor = Color.parseColor("#F59E0B"),
                            fgColor = Color.parseColor("#111827"),
                            bold = true,
                            tagValue = TAG_HANDOFF_DONE_BTN,
                            onClick = actions.onCompleteHandoff,
                        ).apply {
                            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(context, 6)
                        }
                    )
                    subRow.addView(
                        pillButton(
                            context = context,
                            label = "返回欧宝",
                            bgColor = Color.parseColor("#29FFFFFF"),
                            fgColor = Color.parseColor("#F8FAFC"),
                            bold = false,
                            tagValue = TAG_RETURN_APP_BTN,
                            onClick = actions.onReturnToApp,
                        )
                    )
                }
                else -> {
                    if (state.speaking) {
                        subRow.addView(
                            pillButton(
                                context = context,
                                label = "停止播报",
                                bgColor = Color.parseColor("#EF4444"),
                                fgColor = Color.WHITE,
                                bold = true,
                                tagValue = TAG_STOP_SPEAKING_BTN,
                                onClick = actions.onStopSpeaking,
                            ).apply {
                                (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(context, 6)
                            }
                        )
                    } else if (state.voiceListening) {
                        subRow.addView(
                            TextView(context).apply {
                                text = "🎙️ 外设麦收听中"
                                textSize = 11f
                                setTextColor(Color.parseColor("#67E8F9"))
                                layoutParams = LinearLayout.LayoutParams(
                                    LinearLayout.LayoutParams.WRAP_CONTENT,
                                    LinearLayout.LayoutParams.WRAP_CONTENT,
                                ).apply {
                                    marginEnd = dp(context, 8)
                                }
                            }
                        )
                    } else {
                        subRow.addView(
                            pillButton(
                                context = context,
                                label = "🎙️ 语音回答",
                                bgColor = Color.parseColor("#2E06B6D4"),
                                fgColor = Color.parseColor("#67E8F9"),
                                bold = true,
                                tagValue = TAG_VOICE_ANSWER_BTN,
                                onClick = actions.onRetryVoiceAnswer,
                            ).apply {
                                (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(context, 6)
                            }
                        )
                    }
                    subRow.addView(
                        pillButton(
                            context = context,
                            label = "打字回答",
                            bgColor = Color.parseColor("#29FFFFFF"),
                            fgColor = Color.parseColor("#F8FAFC"),
                            bold = true,
                            tagValue = TAG_RETURN_APP_BTN,
                            onClick = actions.onReturnToApp,
                        )
                    )
                }
            }
            root.addView(subRow)
        }

        container.addView(root)
    }

    private fun buildMainTitleText(state: LiveSessionState): String = when (state.phase) {
        CapsulePhase.RUNNING -> {
            val baseStep = state.stepText.ifBlank { "正在操控屏幕…" }
            buildString {
                if (state.stepsCompleted > 0) {
                    append("第").append(state.stepsCompleted).append("步 · ")
                }
                append(baseStep)
                state.liveProgress?.takeIf { it.isNotBlank() }?.let { progress ->
                    append(" · ").append(progress)
                }
            }
        }
        CapsulePhase.SPEAKING -> {
            val content = state.speakingText.ifBlank { state.stepText }.ifBlank { "正在语音播报回复…" }
            "🔊 $content"
        }
        CapsulePhase.ASKING -> {
            val prefix = when {
                state.speaking -> "🔊 "
                state.voiceListening -> "🎙️ "
                else -> ""
            }
            prefix + (state.pendingQuestion ?: state.stepText.ifBlank { "请确认下一步" })
        }
        CapsulePhase.STOPPED -> "已停止"
        CapsulePhase.HANDOFF -> {
            val reason = state.handoffReason?.takeIf { it.isNotBlank() }
            when (state.effectiveHandoffKind()) {
                RiskHandoffKind.CONFIRM ->
                    if (reason != null) "待本人确认 · $reason" else "待本人确认 · 请核对当前页面"
                RiskHandoffKind.SAFETY ->
                    if (reason != null) "安全风险 · $reason" else "安全风险 · 请本人操作"
                RiskHandoffKind.SELF_APP ->
                    if (reason != null) "自身界面 · $reason" else "自身界面 · 请切换到目标应用"
            }
        }
        CapsulePhase.HIDDEN -> ""
    }

    private fun pillButton(
        context: Context,
        label: String,
        bgColor: Int,
        fgColor: Int,
        bold: Boolean,
        tagValue: String,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        tag = tagValue
        text = label
        textSize = 11f
        setTextColor(fgColor)
        typeface = Typeface.create(Typeface.DEFAULT, if (bold) Typeface.BOLD else Typeface.NORMAL)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, 999).toFloat()
            setColor(bgColor)
        }
        setPadding(dp(context, 9), dp(context, 4), dp(context, 9), dp(context, 4))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        isClickable = true
        isFocusable = false
        setOnClickListener { onClick() }
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
}

/**
 * 托管在 ObotAccessibilityService 上的跨应用迷你悬浮胶囊控制器：
 * - 采用 TYPE_ACCESSIBILITY_OVERLAY + FLAG_NOT_FOCUSABLE，零额外悬浮窗授权门槛且绝不压制屏幕软键盘；
 * - 欧宝主界面在前台时自动退隐，切入第三方应用操控期间停靠安全避让区域并支持自由拖拽、松手自动贴左右边；
 * - 按需截图瞬间同步等待隐身后再恢复，防止视觉模型误读自身胶囊文案。
 */
internal class EdgeCapsuleOverlayController(
    private val serviceContext: Context,
    private val scope: CoroutineScope,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = serviceContext.getSystemService(WindowManager::class.java)
    private var hostContainer: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var attached = false

    private val actions = CapsuleActions(
        onHardStop = { StandaloneAgentHost.hardStop() },
        onStopSpeaking = { StandaloneAgentHost.stopSpeaking() },
        onResumeAfterStop = {
            val appCtx = serviceContext.applicationContext
            val store = LocalAgentStore(appCtx, AndroidKeystoreSecretStore(appCtx))
            StandaloneAgentHost.resumeAfterStopOrHandoff(appCtx, store, afterManualHandoff = false)
        },
        onCompleteHandoff = {
            val appCtx = serviceContext.applicationContext
            val store = LocalAgentStore(appCtx, AndroidKeystoreSecretStore(appCtx))
            StandaloneAgentHost.resumeAfterStopOrHandoff(appCtx, store, afterManualHandoff = true)
        },
        onReturnToApp = {
            if (StandaloneAgentHost.sessionState.value.phase == CapsulePhase.STOPPED) {
                StandaloneAgentHost.dismissSessionOverlay()
            }
            runCatching {
                serviceContext.startActivity(
                    Intent(serviceContext, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                )
            }
        },
        onRetryVoiceAnswer = {
            scope.launch(Dispatchers.IO) {
                val appCtx = serviceContext.applicationContext
                val store = LocalAgentStore(appCtx, AndroidKeystoreSecretStore(appCtx))
                StandaloneAgentHost.triggerManualVoiceListen(appCtx, store)
            }
        },
        onDismiss = { StandaloneAgentHost.dismissSessionOverlay() },
    )

    init {
        scope.launch {
            combine(
                StandaloneAgentHost.sessionState,
                mainActivityVisibleFlow,
            ) { session, inMainApp -> session to inMainApp }
                .collectLatest { (session, inMainApp) ->
                    renderOnMain(session, inMainApp)
                }
        }
    }

    private fun renderOnMain(session: LiveSessionState, inMainApp: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { renderOnMain(session, inMainApp) }
            return
        }
        val shouldShow = !inMainApp && session.phase != CapsulePhase.HIDDEN
        if (!shouldShow) {
            detachWindow()
            return
        }
        val container = ensureAttached() ?: return
        EdgeCapsuleViewBuilder.bindInto(container, session, actions)
    }

    /** 按需截图期间短暂隐藏自身胶囊并同步等待生效，防止大模型将欧宝胶囊文字误判为被控应用界面内容。 */
    fun <T> withTemporarilyHiddenForCapture(block: () -> T): T {
        if (!attached) return block()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            val prev = hostContainer?.visibility ?: View.VISIBLE
            hostContainer?.visibility = View.INVISIBLE
            return try {
                block()
            } finally {
                hostContainer?.visibility = prev
            }
        }
        val hideLatch = CountDownLatch(1)
        mainHandler.post {
            hostContainer?.visibility = View.INVISIBLE
            hideLatch.countDown()
        }
        hideLatch.await(60L, TimeUnit.MILLISECONDS)
        return try {
            block()
        } finally {
            mainHandler.post { hostContainer?.visibility = View.VISIBLE }
        }
    }

    fun destroy() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            detachWindow()
        } else {
            mainHandler.post { detachWindow() }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureAttached(): FrameLayout? {
        if (attached && hostContainer != null) return hostContainer
        val wm = windowManager ?: return null
        val density = serviceContext.resources.displayMetrics.density
        val screenWidth = serviceContext.resources.displayMetrics.widthPixels.coerceAtLeast(480)
        val screenHeight = serviceContext.resources.displayMetrics.heightPixels.coerceAtLeast(600)
        val edgeMargin = (8 * density).toInt()
        val slop = ViewConfiguration.get(serviceContext).scaledTouchSlop

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = edgeMargin
            y = (112 * density).toInt()
        }

        val container = object : FrameLayout(serviceContext) {
            private var startRawX = 0f
            private var startRawY = 0f
            private var initialStartX = 0
            private var initialY = 0
            private var dragging = false

            private fun captureDragOrigin() {
                val viewW = width.takeIf { it > 0 } ?: (200 * density).toInt()
                val anchoredEnd = (params.gravity and Gravity.END) == Gravity.END
                initialStartX = if (anchoredEnd) {
                    (screenWidth - viewW - params.x).coerceAtLeast(edgeMargin)
                } else {
                    params.x
                }
                initialY = params.y
            }

            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startRawX = ev.rawX
                        startRawY = ev.rawY
                        captureDragOrigin()
                        dragging = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (abs(ev.rawX - startRawX) > slop || abs(ev.rawY - startRawY) > slop) {
                            dragging = true
                            return true
                        }
                    }
                }
                return super.onInterceptTouchEvent(ev)
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startRawX = event.rawX
                        startRawY = event.rawY
                        captureDragOrigin()
                        dragging = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - startRawX).toInt()
                        val dy = (event.rawY - startRawY).toInt()
                        if (abs(dx) > slop || abs(dy) > slop) dragging = true
                        if (dragging) {
                            val viewW = width.takeIf { it > 0 } ?: (200 * density).toInt()
                            val maxX = (screenWidth - viewW - edgeMargin).coerceAtLeast(edgeMargin)
                            val minY = (48 * density).toInt()
                            val maxY = (screenHeight - (120 * density).toInt()).coerceAtLeast(minY)
                            params.gravity = Gravity.TOP or Gravity.START
                            params.x = (initialStartX + dx).coerceIn(edgeMargin, maxX)
                            params.y = (initialY + dy).coerceIn(minY, maxY)
                            runCatching { wm.updateViewLayout(this, params) }
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (dragging) {
                            val viewW = width.takeIf { it > 0 } ?: (200 * density).toInt()
                            val snapLeft = (params.x + viewW / 2f) < (screenWidth / 2f)
                            params.gravity = Gravity.TOP or if (snapLeft) Gravity.START else Gravity.END
                            params.x = edgeMargin
                            runCatching { wm.updateViewLayout(this, params) }
                        }
                        dragging = false
                        return true
                    }
                }
                return super.onTouchEvent(event)
            }
        }

        val added = runCatching {
            wm.addView(container, params)
        }.isSuccess
        if (!added) return null

        hostContainer = container
        layoutParams = params
        attached = true
        return container
    }

    private fun detachWindow() {
        val view = hostContainer
        hostContainer = null
        layoutParams = null
        if (attached && view != null) {
            runCatching { windowManager?.removeViewImmediate(view) }
        }
        attached = false
    }

    companion object {
        private val mainActivityVisibleFlow = MutableStateFlow(false)

        /** 当前置位 true 的 Activity owner；切换期 outgoing 的 stop/destroy 不得覆盖 incoming 的置位。 */
        private var visibleOwner: Any? = null

        fun setMainActivityVisible(visible: Boolean, owner: Any? = null) {
            if (visible) {
                // 置位转移归属到最新前台 Activity；切换次序中 outgoing 的清除随后到达时因归属不符被忽略。
                if (owner != null) visibleOwner = owner
                mainActivityVisibleFlow.value = true
            } else if (owner == null || visibleOwner === owner) {
                visibleOwner = null
                mainActivityVisibleFlow.value = false
            }
        }

        fun isMainActivityVisible(): Boolean = mainActivityVisibleFlow.value
    }
}
