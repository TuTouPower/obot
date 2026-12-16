package com.obot.app.ui

import android.view.View
import android.view.ViewGroup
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
import com.obot.app.service.CapsuleActions
import com.obot.app.service.EdgeCapsuleViewBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], qualifiers = "w390dp-h844dp-xxhdpi")
class RiskHandoffChatCardUiTest {

    private fun render(
        records: List<TaskRecord> = emptyList(),
        liveSession: LiveSessionState = LiveSessionState(),
        onResumeHandoff: () -> Unit = {},
        onReturnToApp: () -> Unit = {},
        onDismiss: () -> Unit = {},
    ): LinearLayout {
        val context = RuntimeEnvironment.getApplication()
        val stream = LinearLayout(context)
        ChatStreamRenderer.renderChatStream(
            context = context,
            container = stream,
            records = records,
            liveSession = liveSession,
            activeWakeWord = "",
            copiedRecordId = null,
            scopeMode = AgentScopeMode.DAILY,
            onCopyRecord = {},
            onQuickSuggestion = {},
            onResumeHandoff = onResumeHandoff,
            onReturnToApp = onReturnToApp,
            onDismissSession = onDismiss,
        )
        return stream
    }

    private fun collectVisibleText(root: View): String {
        val sb = StringBuilder()
        fun visit(view: View) {
            if (view.visibility != View.VISIBLE) return
            if (view is TextView) sb.append(view.text).append('\n')
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i))
            }
        }
        visit(root)
        return sb.toString()
    }

    private fun findTextViewByExactText(root: View, exact: String): TextView? {
        var found: TextView? = null
        fun visit(view: View) {
            if (found != null || view.visibility != View.VISIBLE) return
            if (view is TextView && view.text.toString() == exact) {
                found = view
                return
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i))
            }
        }
        visit(root)
        return found
    }

    private fun confirmRecord() = TaskRecord(
        id = "confirm",
        goal = "点一杯热奶茶",
        status = LocalAgentRuntime.STATUS_BLOCKED_RISK,
        reply = "已选好热奶茶并来到支付页，请本人核对金额后完成付款",
        createdAtMs = 1_000L,
        blockedReason = "等待本人确认支付",
        handoffKind = RiskHandoffKind.CONFIRM,
    )

    private fun safetyRecord() = TaskRecord(
        id = "safety",
        goal = "清理账号缓存",
        status = LocalAgentRuntime.STATUS_BLOCKED_RISK,
        reply = "动作涉及删除，为避免数据丢失，请本人核对后我再继续",
        createdAtMs = 2_000L,
        blockedReason = "动作涉及删除操作",
        handoffKind = RiskHandoffKind.SAFETY,
    )

    @Test
    fun `confirm card alone shows confirm status amber accent and no safety wording`() {
        val context = RuntimeEnvironment.getApplication()
        val stream = render(records = listOf(confirmRecord()))
        val text = collectVisibleText(stream)
        assertTrue("常规交接应展示待本人确认: $text", text.contains("待本人确认"))
        assertTrue("常规交接应展示模型上下文文案: $text", text.contains("已选好热奶茶并来到支付页"))
        assertTrue("应展示具体确认原因: $text", text.contains("等待本人确认支付"))
        assertFalse("CONFIRM 单卡不得混入 SAFETY 文案: $text", text.contains("安全风险"))
        assertFalse("历史卡不得要求点击实时会话条按钮: $text", text.contains("我已处理，继续"))
        assertTrue("历史卡须给出可执行下一步: $text", text.contains("重新发起任务"))

        val status = findTextViewByExactText(stream, "待本人确认")
        assertNotNull(status)
        assertEquals(
            ContextCompat.getColor(context, R.color.amber_accent),
            status!!.currentTextColor,
        )
    }

    @Test
    fun `safety card alone shows safety status danger accent and no confirm wording`() {
        val context = RuntimeEnvironment.getApplication()
        val stream = render(records = listOf(safetyRecord()))
        val text = collectVisibleText(stream)
        assertTrue("安全风险应展示明确告警: $text", text.contains("安全风险已停手"))
        assertTrue("应展示具体安全原因: $text", text.contains("动作涉及删除操作"))
        assertFalse("SAFETY 单卡不得混入 CONFIRM 待本人确认状态: $text", text.contains("待本人确认"))

        val status = findTextViewByExactText(stream, "安全风险已停手")
        assertNotNull(status)
        assertEquals(
            ContextCompat.getColor(context, R.color.danger_accent),
            status!!.currentTextColor,
        )
    }

    @Test
    fun `self app card and capsule never show model technical instructions`() {
        val userMessage = "检测到当前停留在欧宝自身界面，已暂停以免误操作，请切换到目标应用后我再继续"
        val record = TaskRecord(
            id = "self-app",
            goal = "打开美团",
            status = LocalAgentRuntime.STATUS_BLOCKED_RISK,
            reply = userMessage,
            createdAtMs = 1_000L,
            blockedReason = "禁止对本助手自身界面执行点击或输入动作，请切换到目标应用",
            handoffKind = RiskHandoffKind.SELF_APP,
        )
        val cardText = collectVisibleText(render(records = listOf(record)))
        assertTrue("自身界面卡须展示独立状态: $cardText", cardText.contains("自身界面已停手"))
        assertTrue("自身界面卡须展示用户化说明: $cardText", cardText.contains("自身界面"))
        assertFalse("卡片不得展示 home 技术指令: $cardText", cardText.lowercase().contains("home"))
        assertFalse("卡片不得展示 launch 技术指令: $cardText", cardText.lowercase().contains("launch"))
        assertFalse("自身界面卡不得套用安全风险标题: $cardText", cardText.contains("安全风险已停手"))
        assertFalse("自身界面卡不得套用待本人确认标题: $cardText", cardText.contains("待本人确认"))

        // SELF_APP 卡片状态色为第三色，区别于 CONFIRM 琥珀与 SAFETY 红。
        val context = RuntimeEnvironment.getApplication()
        val selfStatus = findTextViewByExactText(render(records = listOf(record)), "自身界面已停手")
        assertNotNull(selfStatus)
        assertEquals(
            ContextCompat.getColor(context, R.color.self_app_accent),
            selfStatus!!.currentTextColor,
        )
        assertFalse(
            selfStatus.currentTextColor == ContextCompat.getColor(context, R.color.amber_accent),
        )

        val capsule = EdgeCapsuleViewBuilder.createAndBind(
            context,
            LiveSessionState(
                phase = CapsulePhase.HANDOFF,
                handoffKind = RiskHandoffKind.SELF_APP,
                handoffReason = userMessage,
            ),
            CapsuleActions(
                onHardStop = {},
                onResumeAfterStop = {},
                onCompleteHandoff = {},
                onReturnToApp = {},
            ),
        )
        val capsuleText = collectVisibleText(capsule)
        assertTrue("胶囊须展示自身界面标题: $capsuleText", capsuleText.contains("自身界面"))
        assertFalse("胶囊不得展示 home 技术指令: $capsuleText", capsuleText.lowercase().contains("home"))
        assertFalse("胶囊不得展示 launch 技术指令: $capsuleText", capsuleText.lowercase().contains("launch"))
        // 标题前缀互斥：主标题必须以「自身界面 ·」开头，不得套用 CONFIRM/SAFETY 前缀。
        assertFalse("胶囊不得套用待本人确认前缀: $capsuleText", capsuleText.contains("待本人确认"))
        assertFalse("胶囊不得套用安全风险前缀: $capsuleText", capsuleText.contains("安全风险"))
        val capsuleTitle = capsule.findViewWithTag<TextView>(EdgeCapsuleViewBuilder.TAG_MAIN_TEXT)
        assertNotNull(capsuleTitle)
        assertTrue(
            "胶囊主标题须以自身界面前缀开头: ${capsuleTitle!!.text}",
            capsuleTitle.text.toString().startsWith("自身界面 ·"),
        )
        assertEquals(
            android.graphics.Color.parseColor("#C4B5FD"),
            capsuleTitle.currentTextColor,
        )
        assertFalse(
            capsuleTitle.currentTextColor == android.graphics.Color.parseColor("#FDE68A"),
        )
        // 胶囊边框与圆点同为 SELF_APP 第三色（与标题三处独立分支，单独回退 CONFIRM 色须变红）。
        val rootCardBg = (capsule as ViewGroup).getChildAt(0).background as android.graphics.drawable.GradientDrawable
        assertEquals(
            android.graphics.Color.parseColor("#8B5CF6"),
            Shadows.shadowOf(rootCardBg).strokeColor,
        )
        val gradientFills = mutableListOf<Int>()
        fun collectFills(view: View) {
            (view.background as? android.graphics.drawable.GradientDrawable)?.let { gradientFills += it.color?.defaultColor ?: 0 }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) collectFills(view.getChildAt(i))
            }
        }
        collectFills(capsule)
        assertTrue(
            "胶囊圆点须为 SELF_APP 第三色填充: $gradientFills",
            gradientFills.contains(android.graphics.Color.parseColor("#8B5CF6")),
        )
    }

    @Test
    fun `live handoff card keeps resume return and collapse actions`() {
        var resumed = 0
        var returned = 0
        var dismissed = 0
        val stream = render(
            liveSession = LiveSessionState(
                phase = CapsulePhase.HANDOFF,
                handoffKind = RiskHandoffKind.SAFETY,
                handoffReason = "检测到密码输入框",
            ),
            onResumeHandoff = { resumed++ },
            onReturnToApp = { returned++ },
            onDismiss = { dismissed++ },
        )
        val resume = stream.findViewWithTag<View>(ChatStreamRenderer.TAG_RESUME_HANDOFF_BTN)
        val returnButton = stream.findViewWithTag<View>(ChatStreamRenderer.TAG_RETURN_APP_BTN)
        val dismiss = stream.findViewWithTag<View>(ChatStreamRenderer.TAG_DISMISS_SESSION_BTN)
        assertNotNull(resume)
        assertNotNull(returnButton)
        assertNotNull(dismiss)
        assertEquals("我已处理，继续", (resume as TextView).text.toString())
        resume.performClick()
        returnButton.performClick()
        dismiss.performClick()
        assertEquals(1, resumed)
        assertEquals(1, returned)
        assertEquals(1, dismissed)
    }

    @Test
    fun `self app live session bar primary button uses third color distinct from confirm`() {
        val context = RuntimeEnvironment.getApplication()
        val stream = render(
            liveSession = LiveSessionState(
                phase = CapsulePhase.HANDOFF,
                handoffKind = RiskHandoffKind.SELF_APP,
                handoffReason = "检测到当前停留在欧宝自身界面",
            ),
        )
        val resume = stream.findViewWithTag<TextView>(ChatStreamRenderer.TAG_RESUME_HANDOFF_BTN)
        assertNotNull(resume)
        val bg = resume!!.background as? android.graphics.drawable.GradientDrawable
        assertNotNull(bg)
        assertEquals(
            ContextCompat.getColor(context, R.color.self_app_accent),
            bg!!.color?.defaultColor,
        )
        assertFalse(
            bg.color?.defaultColor == ContextCompat.getColor(context, R.color.amber_accent),
        )
        // 前景为白色（区别于 CONFIRM 的深色 amber_button_text），单独回退须变红。
        assertEquals(android.graphics.Color.WHITE, resume.currentTextColor)
    }

    @Test
    fun `handoff card with three button bar fits 330dp column width`() {
        val context = RuntimeEnvironment.getApplication()
        val stream = render(
            records = listOf(confirmRecord()),
            liveSession = LiveSessionState(
                phase = CapsulePhase.HANDOFF,
                handoffKind = RiskHandoffKind.CONFIRM,
                handoffReason = "已选好热奶茶并来到支付页，请本人核对金额后完成付款",
            ),
        )
        val resume = stream.findViewWithTag<TextView>(ChatStreamRenderer.TAG_RESUME_HANDOFF_BTN)
        val returnButton = stream.findViewWithTag<TextView>(ChatStreamRenderer.TAG_RETURN_APP_BTN)
        val dismiss = stream.findViewWithTag<TextView>(ChatStreamRenderer.TAG_DISMISS_SESSION_BTN)
        assertNotNull("须渲染 HANDOFF 三按钮操作条：我已处理，继续", resume)
        assertNotNull("须渲染 HANDOFF 三按钮操作条：返回欧宝", returnButton)
        assertNotNull("须渲染 HANDOFF 三按钮操作条：收起", dismiss)
        assertEquals("我已处理，继续", resume!!.text.toString())
        assertEquals("返回欧宝", returnButton!!.text.toString())
        assertEquals("收起", dismiss.text.toString())

        val density = context.resources.displayMetrics.density
        val limitPx = (330 * density).toInt()

        // 判别性量测：UNSPECIFIED 取内在宽度，错误实现把按钮做宽时下列断言必红
        // （EXACTLY 约束下 measuredWidth 恒不超过上限，属恒真断言，故不使用）。
        stream.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        assertTrue(
            "聊天流内在宽度不得超过 330dp 列宽: measured=${stream.measuredWidth} limit=$limitPx",
            stream.measuredWidth <= limitPx,
        )
        for (i in 0 until stream.childCount) {
            val child = stream.getChildAt(i)
            child.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            assertTrue(
                "330dp 列宽下子行内在宽度不得溢出: index=$i measured=${child.measuredWidth} limit=$limitPx",
                child.measuredWidth <= limitPx,
            )
        }

        // 三按钮内在宽度之和（含间距）不得超过卡片列宽上限。
        val buttons = listOf(resume, returnButton, dismiss)
        var totalPx = 0
        buttons.forEach { btn ->
            btn.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            totalPx += btn.measuredWidth
        }
        val marginPx = (16 * density).toInt()
        assertTrue(
            "HANDOFF 三按钮条内在总宽 ${totalPx + marginPx}px 不得超过 330dp 列宽 $limitPx}px",
            totalPx + marginPx <= limitPx,
        )

        // EXACTLY 330dp 布局后三按钮右缘均不得超宽（右缘断言可失败，非量测恒真）。
        val screen = FrameLayout(context).apply { addView(stream) }
        screen.measure(
            View.MeasureSpec.makeMeasureSpec(limitPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        screen.layout(0, 0, limitPx, screen.measuredHeight)
        for ((index, btn) in buttons.withIndex()) {
            assertTrue(
                "三按钮条第 $index 个按钮右缘不得超出 330dp 列宽: right=${btn.right} limit=$limitPx",
                btn.right <= limitPx,
            )
        }
    }
}
