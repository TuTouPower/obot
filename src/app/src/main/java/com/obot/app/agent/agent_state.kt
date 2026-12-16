package com.obot.app.agent

import org.json.JSONArray
import org.json.JSONObject

internal data class AgentState(
    val config: AgentConfig = AgentConfig(),
    val records: List<TaskRecord> = emptyList(),
    val memory: Map<String, String> = emptyMap(),
) {
    fun encode(): String = JSONObject()
        .put("version", VERSION)
        .put("config", JSONObject()
            .put("vlm_profiles", JSONArray().apply {
                config.vlmProfiles.forEach { profile ->
                    put(JSONObject()
                        .put("id", profile.id)
                        .put("display_name", profile.displayName)
                        .put("template", profile.template.name)
                        .put("base_url", profile.baseUrl)
                        .put("api_key", profile.apiKey)
                        .put("model", profile.model))
                }
            })
            .put("active_vlm_profile_id", config.activeVlmProfileId ?: JSONObject.NULL)
            .put("scope_mode", config.scopeMode.name)
            .put("announce_steps", config.announceSteps)
            .put("execution_limit_mode", config.executionLimitMode.name)
            .put("max_steps", config.maxSteps)
            .put("max_duration_sec", config.maxDurationSec)
            .put("stuck_threshold", config.stuckThreshold)
            .put("capture_short_side", config.captureMaxShortSide)
            .put("max_history", config.maxHistory)
            .put("history_days", config.historyMaxAgeDays)
            .put("runtime_log_quota_mb", config.runtimeLogQuotaMb)
            .put("api_enabled", config.apiEnabled)
            .put("api_port", config.apiPort)
            .put("pointer_policy", config.pointerPolicy.storageValue)
            .put("theme_mode", config.themeMode.storageValue)
            .put("risk_guard_enabled", config.riskGuardEnabled)
            .put("keep_awake_enabled", config.keepAwakeEnabled)
            .put("voice_source_mode", config.voiceSourceMode.name)
            .put("minimal_mode", config.minimalMode)
            .put("device_id", config.deviceId)
            .put("device_name", config.deviceName))
        .put("task_records", JSONArray().apply {
            records.forEach { record ->
                put(JSONObject()
                    .put("id", record.id)
                    .put("goal", record.goal)
                    .put("status", record.status)
                    .put("reply", record.reply)
                    .put("steps", record.steps)
                    .put("createdAtMs", record.createdAtMs)
                    .put("notes", JSONArray(record.notes))
                    .put("note_entries", JSONArray().apply {
                        record.noteEntries.forEach { entry ->
                            put(JSONObject().put("text", entry.text).put("step", entry.step).put("source", entry.source))
                        }
                    })
                    .put("note_progress", record.noteProgress ?: JSONObject.NULL)
                    .put("source", record.source)
                    .put("wake_word", record.wakeWord)
                    .put("blocked_reason", record.blockedReason)
                    .put("handoff_kind", record.handoffKind?.name?.lowercase() ?: JSONObject.NULL))
            }
        })
        .put("user_memory", JSONObject(memory))
        .toString()

    companion object {
        private const val VERSION = 3

        fun decode(raw: String): AgentState {
            val root = JSONObject(raw)
            val version = root.get("version") as Int
            require(version in 2..VERSION) { "此版本无法读取存储格式" }
            val config = root.getJSONObject("config")
            return AgentState(
                config = AgentConfig(
                    vlmProfiles = readProfiles(config.getJSONArray("vlm_profiles")),
                    activeVlmProfileId = if (config.isNull("active_vlm_profile_id")) {
                        null
                    } else {
                        config.string("active_vlm_profile_id")
                    },
                    scopeMode = AgentScopeMode.valueOf(config.string("scope_mode")),
                    announceSteps = config.get("announce_steps") as Boolean,
                    executionLimitMode = if (config.has("execution_limit_mode")) {
                        ExecutionLimitMode.valueOf(config.string("execution_limit_mode"))
                    } else {
                        ExecutionLimitMode.STEPS
                    },
                    maxSteps = config.int("max_steps"),
                    maxDurationSec = if (config.has("max_duration_sec")) {
                        config.int("max_duration_sec")
                    } else {
                        AgentConfig.DEFAULT_MAX_DURATION_SEC
                    },
                    stuckThreshold = config.int("stuck_threshold"),
                    captureMaxShortSide = if (config.has("capture_short_side")) {
                        config.int("capture_short_side").also {
                            require(it in AgentConfig.MIN_CAPTURE_SHORT_SIDE..AgentConfig.MAX_CAPTURE_SHORT_SIDE)
                        }
                    } else {
                        AgentConfig.DEFAULT_CAPTURE_SHORT_SIDE
                    },
                    maxHistory = config.int("max_history").also { require(it > 0) },
                    historyMaxAgeDays = config.int("history_days").also { require(it > 0) },
                    runtimeLogQuotaMb = if (config.has("runtime_log_quota_mb")) {
                        config.int("runtime_log_quota_mb").also {
                            require(it in AgentConfig.MIN_RUNTIME_LOG_QUOTA_MB..AgentConfig.MAX_RUNTIME_LOG_QUOTA_MB)
                        }
                    } else {
                        AgentConfig.DEFAULT_RUNTIME_LOG_QUOTA_MB
                    },
                    apiEnabled = if (config.has("api_enabled")) config.getBoolean("api_enabled") else false,
                    apiPort = if (config.has("api_port")) {
                        config.int("api_port").also { require(it in AgentConfig.MIN_API_PORT..AgentConfig.MAX_API_PORT) }
                    } else {
                        AgentConfig.DEFAULT_API_PORT
                    },
                    // api_token 为已删除的死字段：老快照含此键时直接忽略（t0198）。
                    pointerPolicy = if (config.has("pointer_policy")) {
                        com.obot.app.executor.BlePointerPolicy.fromStorage(config.string("pointer_policy"))
                    } else {
                        com.obot.app.executor.BlePointerPolicy.AUTO
                    },
                    themeMode = if (config.has("theme_mode")) {
                        com.obot.app.ui.ThemeMode.fromStorage(config.string("theme_mode"))
                    } else {
                        com.obot.app.ui.ThemeMode.SYSTEM
                    },
                    riskGuardEnabled = if (config.has("risk_guard_enabled")) {
                        config.getBoolean("risk_guard_enabled")
                    } else {
                        true
                    },
                    keepAwakeEnabled = if (config.has("keep_awake_enabled")) {
                        config.getBoolean("keep_awake_enabled")
                    } else {
                        false
                    },
                    voiceSourceMode = if (config.has("voice_source_mode")) {
                        VoiceSourceMode.valueOf(config.string("voice_source_mode"))
                    } else {
                        VoiceSourceMode.AUTO
                    },
                    deviceId = if (config.has("device_id")) config.string("device_id") else "",
                    deviceName = if (config.has("device_name")) config.string("device_name") else "",
                    minimalMode = if (config.has("minimal_mode")) config.getBoolean("minimal_mode") else false,
                ),
                records = readRecords(root.getJSONArray("task_records")),
                memory = readMemory(root.getJSONObject("user_memory")),
            )
        }

        fun readRecords(array: JSONArray): List<TaskRecord> = (0 until array.length()).map { index ->
            val record = array.getJSONObject(index)
            val rawNotes = if (record.has("notes") && !record.isNull("notes")) {
                val arrayNotes = record.getJSONArray("notes")
                (0 until arrayNotes.length()).map { idx -> arrayNotes.get(idx) as String }
            } else {
                emptyList()
            }
            val noteProgress = if (record.has("note_progress") && !record.isNull("note_progress")) {
                record.string("note_progress")
            } else {
                null
            }
            val source = if (record.has("source") && !record.isNull("source")) {
                record.string("source")
            } else {
                TaskRecord.SOURCE_TYPED
            }
            val wakeWord = if (record.has("wake_word") && !record.isNull("wake_word")) {
                record.string("wake_word")
            } else {
                ""
            }
            val blockedReason = if (record.has("blocked_reason") && !record.isNull("blocked_reason")) {
                record.string("blocked_reason")
            } else {
                ""
            }
            val handoffKind = if (record.has("handoff_kind") && !record.isNull("handoff_kind")) {
                RiskHandoffKind.fromWire(record.optString("handoff_kind"))
            } else {
                null
            }
            val parsedEntries = if (record.has("note_entries") && !record.isNull("note_entries")) {
                val arr = record.getJSONArray("note_entries")
                (0 until arr.length()).mapNotNull { idx ->
                    val obj = arr.optJSONObject(idx) ?: return@mapNotNull null
                    val txt = obj.optString("text", "")
                    if (txt.isEmpty()) null else NotebookEntry(txt, obj.optInt("step", 0), obj.optString("source", ""))
                }
            } else {
                rawNotes.map { NotebookEntry(it) }
            }
            TaskRecord(
                id = record.string("id"),
                goal = record.string("goal"),
                status = record.string("status"),
                reply = record.string("reply"),
                steps = record.int("steps"),
                createdAtMs = record.integral("createdAtMs"),
                notes = rawNotes,
                noteProgress = noteProgress,
                source = source,
                wakeWord = wakeWord,
                blockedReason = blockedReason,
                handoffKind = handoffKind,
            ).withNoteEntries(parsedEntries)
        }

        fun readMemory(memory: JSONObject): Map<String, String> =
            memory.keys().asSequence().associateWith { memory.string(it) }

        fun readProfiles(array: JSONArray): List<VlmProfile> = (0 until array.length()).map { index ->
            val profile = array.getJSONObject(index)
            VlmProfile(
                id = profile.string("id"),
                displayName = profile.string("display_name"),
                template = VlmTemplate.entries.firstOrNull { it.name == profile.optString("template") }
                    ?: VlmTemplate.CUSTOM_OPENAI_COMPATIBLE,
                baseUrl = profile.string("base_url"),
                apiKey = profile.string("api_key"),
                model = profile.string("model"),
            )
        }

        private fun JSONObject.string(key: String): String = get(key) as String

        private fun JSONObject.int(key: String): Int = get(key) as Int

        private fun JSONObject.integral(key: String): Long = when (val value = get(key)) {
            is Long -> value
            is Int -> value.toLong()
            else -> error("无效存储字段：$key")
        }
    }
}
