package com.obot.app.api

import com.obot.app.ui.CheckupItem
import com.obot.app.ui.CheckupReport
import com.obot.app.ui.QuickFixAction
import com.obot.app.ui.ReadinessLightId
import com.obot.app.ui.ReadinessLightState
import com.obot.app.ui.ReadinessSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class ApiReadinessTest {
    private fun report(): CheckupReport {
        val vlm = CheckupItem(
            id = ApiReadiness.VLM_ITEM_ID,
            light = ReadinessLightId.MODEL_API,
            title = "多模态大模型接口",
            ready = false,
            severity = ReadinessSeverity.ERROR,
            reason = "尚未添加多模态大模型",
            fixLabel = "去添加模型",
            fixAction = QuickFixAction.OPEN_AGENT_SETTINGS,
        )
        val okay = CheckupItem(
            id = "accessibility",
            light = ReadinessLightId.SCREEN_AND_NOTIFICATION,
            title = "无障碍看屏服务",
            ready = true,
            severity = ReadinessSeverity.READY,
            reason = "已绑定",
            fixLabel = "",
            fixAction = QuickFixAction.NONE,
        )
        val lights = listOf(
            ReadinessLightState(
                id = ReadinessLightId.MODEL_API,
                title = "大模型接口",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                badgeText = "待处理",
                summary = "多模态大模型接口",
                focusItemId = ApiReadiness.VLM_ITEM_ID,
            ),
            ReadinessLightState(
                id = ReadinessLightId.SCREEN_AND_NOTIFICATION,
                title = "看屏与通知",
                ready = true,
                severity = ReadinessSeverity.READY,
                badgeText = "已就绪",
                summary = "已就绪",
                focusItemId = "accessibility",
            ),
        )
        return CheckupReport(lights, listOf(vlm, okay), allReady = false, abnormalCount = 1, overallSummary = "")
    }

    @Test
    fun `minimal mode report yields vlm not applicable and all ready`() {
        val vlm = CheckupItem(
            id = ApiReadiness.VLM_ITEM_ID,
            light = ReadinessLightId.MODEL_API,
            title = "多模态大模型接口",
            ready = true,
            severity = ReadinessSeverity.READY,
            reason = "极简模式不配置端侧大模型，电脑控制与外设直控不受影响",
            fixLabel = "",
            fixAction = QuickFixAction.NONE,
            applicable = false,
        )
        val ok = CheckupItem(
            id = "accessibility",
            light = ReadinessLightId.SCREEN_AND_NOTIFICATION,
            title = "无障碍看屏服务",
            ready = true,
            severity = ReadinessSeverity.READY,
            reason = "已绑定",
            fixLabel = "",
            fixAction = QuickFixAction.NONE,
        )
        val lights = listOf(
            ReadinessLightState(
                id = ReadinessLightId.MODEL_API,
                title = "大模型接口",
                ready = true,
                severity = ReadinessSeverity.READY,
                badgeText = "已就绪",
                summary = "已就绪",
                focusItemId = ApiReadiness.VLM_ITEM_ID,
            ),
        )
        val report = CheckupReport(lights, listOf(vlm, ok), allReady = true, abnormalCount = 0, overallSummary = "")
        val json = ApiReadiness.toJson(report, minimalMode = true)
        assertTrue(json.getBoolean("minimal_mode"))
        assertFalse(json.getBoolean("vlm_applicable"))
        assertTrue(json.getBoolean("all_ready"))
        assertEquals(0, json.getInt("abnormal_count"))
        val items = json.getJSONArray("items")
        val vlmJson = (0 until items.length()).map { items.getJSONObject(it) }
            .first { it.getString("id") == ApiReadiness.VLM_ITEM_ID }
        assertFalse(vlmJson.getBoolean("applicable"))
    }

    @Test
    fun `standalone keeps vlm item as a real blocker`() {
        val json = ApiReadiness.toJson(report())
        assertFalse(json.getBoolean("minimal_mode"))
        assertTrue(json.getBoolean("vlm_applicable"))
        assertFalse(json.getBoolean("all_ready"))
        val items = json.getJSONArray("items")
        val vlm = (0 until items.length()).map { items.getJSONObject(it) }
            .first { it.getString("id") == ApiReadiness.VLM_ITEM_ID }
        assertFalse(vlm.getBoolean("ready"))
        assertTrue(vlm.getBoolean("applicable"))
    }

}
