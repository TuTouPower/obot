package com.obot.app.api

import com.obot.app.ui.CheckupReport
import org.json.JSONArray
import org.json.JSONObject

/**
 * 就绪状态 JSON：与手机端体检共用 `ReadinessDiagnostics` 的四灯与条目清单。
 * `vlm_applicable` 与条目 `applicable` 同源于诊断结果：极简模式（t0197）下
 * VLM 与离线 ASR 条目不适用、不计入异常，无障碍/外设就绪即整体就绪。
 */
internal object ApiReadiness {
    const val VLM_ITEM_ID = "vlm_config"

    fun toJson(report: CheckupReport, minimalMode: Boolean = false): JSONObject {
        val lights = JSONArray()
        report.lights.forEach { light ->
            lights.put(
                JSONObject()
                    .put("id", light.id.name.lowercase())
                    .put("title", light.title)
                    .put("ready", light.ready)
                    .put("severity", light.severity.name.lowercase())
                    .put("badge", light.badgeText)
                    .put("summary", light.summary),
            )
        }
        val items = JSONArray()
        report.items.forEach { item ->
            items.put(
                JSONObject()
                    .put("id", item.id)
                    .put("light", item.light.name.lowercase())
                    .put("title", item.title)
                    .put("ready", item.ready)
                    .put("severity", item.severity.name.lowercase())
                    .put("reason", item.reason)
                    .put("fix_action", item.fixAction.name.lowercase())
                    .put("fix_label", item.fixLabel)
                    .put("applicable", item.applicable),
            )
        }
        val abnormal = items.length().let { count ->
            (0 until count).count { index ->
                val entry = items.getJSONObject(index)
                entry.getBoolean("applicable") && !entry.getBoolean("ready")
            }
        }
        val vlmApplicable = report.item(VLM_ITEM_ID)?.applicable ?: true
        return JSONObject()
            .put("ok", true)
            .put("edition", OpenApiController.EDITION_STANDALONE)
            .put("minimal_mode", minimalMode)
            .put("vlm_applicable", vlmApplicable)
            .put("all_ready", abnormal == 0)
            .put("abnormal_count", abnormal)
            .put("overall_summary", if (abnormal == 0) "整机可用：四项核心能力均已就绪" else "发现 $abnormal 项待处理")
            .put("lights", lights)
            .put("items", items)
    }
}
