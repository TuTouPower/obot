package com.obot.app.bridge

import org.json.JSONException
import org.json.JSONObject
import kotlin.math.roundToInt

class HidProtocolException(message: String) : Exception(message)

enum class HidMode { USB_ABS, BLE_ABS, BLE_REL, UNKNOWN }

/** 当前活跃控制传输；旧固件不回报 `transport` 时为 null。 */
enum class ControlTransport { NONE, USB_CDC, BLE_GATT }

/** 外接 I2S 硅麦能力；旧固件不上报该字段时为 UNKNOWN（按带麦外设处理）。 */
enum class HidMicState { UNKNOWN, READY, ABSENT }

/** 外设主动控制事件：BOOT 短按开麦请求或任务运行态硬件急停。 */
enum class PeripheralControlEvent { BUTTON_MIC_REQUEST, BUTTON_STOP }

data class WakeWordCatalog(
    val active: String?,
    val words: List<String>,
)

object HidProtocol {
    const val MAX_REQUEST_BYTES = 512

    fun axis(normalized: Int): Int =
        (normalized.coerceIn(0, 1000) * 32767.0 / 1000.0).roundToInt()

    fun buildRequest(id: Int, command: String): String {
        require(id > 0) { "请求序号必须为正数" }
        if (command.contains('\n') || command.contains('\r')) {
            throw HidProtocolException("命令不支持换行")
        }
        val line = "$id $command"
        if (line.toByteArray(Charsets.UTF_8).size > MAX_REQUEST_BYTES) {
            throw HidProtocolException("请求行超过 $MAX_REQUEST_BYTES 字节")
        }
        return line
    }

    fun parseStatus(statusJson: String): HidStatus {
        val json = parseJsonObject(statusJson, "状态 JSON 非法")
        val mode = parseModeValue(json.opt("mode") as? String)
        if (mode == HidMode.UNKNOWN) {
            throw HidProtocolException("未知或过期的 HID 模式: ${json.opt("mode")}")
        }
        val usbState = requireEnumString(json, "usb", setOf("ok", "asleep"))
        val bleState = requireEnumString(json, "ble", setOf("ok", "unavailable"))
        val bleAbs = requireBoolean(json, "ble_abs")
        val pathGuard = requireBoolean(json, "path_guard")
        val keyboard = requireBoolean(json, "keyboard")
        val blePaired = optionalBoolean(json, "ble_paired")
        val pairingWindowOpen = optionalBoolean(json, "pairing_window_open")
        val pairingWindowRemainingSec = optionalNonNegativeInt(json, "pairing_window_remaining_sec")
        val micState = when {
            !json.has("mic") || json.isNull("mic") -> HidMicState.UNKNOWN
            else -> when (val raw = json.opt("mic") as? String) {
                "ready" -> HidMicState.READY
                "absent" -> HidMicState.ABSENT
                "unknown" -> HidMicState.UNKNOWN
                null -> throw HidProtocolException("状态字段 mic 必须为字符串")
                else -> throw HidProtocolException("状态字段 mic 取值非法: $raw")
            }
        }
        val bleHidReady = bleState == "ok"
        val hidReady = if (mode == HidMode.USB_ABS) usbState == "ok" else bleHidReady
        val boardId = when {
            !json.has("board_id") || json.isNull("board_id") -> ""
            else -> (json.opt("board_id") as? String)
                ?: throw HidProtocolException("状态字段 board_id 必须为字符串")
        }
        val boardProfile = when {
            !json.has("board_profile") || json.isNull("board_profile") -> ""
            else -> (json.opt("board_profile") as? String)
                ?: throw HidProtocolException("状态字段 board_profile 必须为字符串")
        }
        val transport = parseControlTransport(json)
        return HidStatus(
            mode = mode,
            bleAbsCapable = bleAbs,
            pathGuard = pathGuard,
            keyboardEnabled = keyboard,
            usbState = usbState,
            bleState = bleState,
            bleHidReady = bleHidReady,
            hidReady = hidReady,
            blePaired = blePaired,
            pairingWindowOpen = pairingWindowOpen,
            pairingWindowRemainingSec = pairingWindowRemainingSec,
            micState = micState,
            transport = transport,
            boardId = boardId,
            boardProfile = boardProfile,
        )
    }

    /**
     * `transport` 为可选附加字段（`usb_cdc` / `ble_gatt` / `none`）：旧固件不上报时
     * 返回 null，由宿主按实际链路补充；一旦上报则严格校验取值。
     */
    private fun parseControlTransport(json: JSONObject): ControlTransport? {
        if (!json.has("transport") || json.isNull("transport")) return null
        val raw = json.opt("transport") as? String
            ?: throw HidProtocolException("状态字段 transport 必须为字符串")
        return when (raw) {
            "usb_cdc" -> ControlTransport.USB_CDC
            "ble_gatt" -> ControlTransport.BLE_GATT
            "none" -> ControlTransport.NONE
            else -> throw HidProtocolException("状态字段 transport 取值非法: $raw")
        }
    }

    /** 解析外设主动事件；普通 status JSON 返回 null。 */
    fun parseControlEvent(raw: String): PeripheralControlEvent? {
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (!json.has("event")) return null
        return when (json.opt("event") as? String) {
            "button_mic" -> PeripheralControlEvent.BUTTON_MIC_REQUEST
            "button_stop" -> PeripheralControlEvent.BUTTON_STOP
            else -> null
        }
    }

    fun parseWakeList(rawJson: String): WakeWordCatalog {
        val json = parseJsonObject(rawJson, "唤醒词列表 JSON 非法")
        val active = when {
            !json.has("active") || json.isNull("active") -> null
            else -> {
                val rawActive = json.opt("active") as? String
                    ?: throw HidProtocolException("唤醒词 active 字段必须为字符串或 null")
                rawActive.takeIf { it.isNotBlank() }
            }
        }
        if (!json.has("words") || json.isNull("words")) {
            throw HidProtocolException("唤醒词列表缺少 words 数组")
        }
        val wordsArray = json.optJSONArray("words")
            ?: throw HidProtocolException("唤醒词 words 字段必须为数组")
        val words = ArrayList<String>(wordsArray.length())
        for (index in 0 until wordsArray.length()) {
            val item = wordsArray.opt(index) as? String
                ?: throw HidProtocolException("唤醒词条目必须为字符串")
            if (item.isNotBlank()) words.add(item)
        }
        return WakeWordCatalog(active = active, words = words)
    }

    private fun parseModeValue(raw: String?): HidMode = when (raw) {
        "usb_abs" -> HidMode.USB_ABS
        "ble_abs" -> HidMode.BLE_ABS
        "ble_rel" -> HidMode.BLE_REL
        else -> HidMode.UNKNOWN
    }

    private fun parseJsonObject(raw: String, errorMessage: String): JSONObject = try {
        JSONObject(raw)
    } catch (error: JSONException) {
        throw HidProtocolException("$errorMessage: ${error.message}")
    }

    private fun requireEnumString(json: JSONObject, key: String, allowed: Set<String>): String {
        if (!json.has(key) || json.isNull(key)) {
            throw HidProtocolException("状态缺少必需字段: $key")
        }
        val raw = json.opt(key) as? String
            ?: throw HidProtocolException("状态字段 $key 必须为字符串")
        if (raw !in allowed) {
            throw HidProtocolException("状态字段 $key 取值非法: $raw")
        }
        return raw
    }

    private fun requireBoolean(json: JSONObject, key: String): Boolean {
        if (!json.has(key) || json.isNull(key)) {
            throw HidProtocolException("状态缺少必需布尔字段: $key")
        }
        return json.opt(key) as? Boolean
            ?: throw HidProtocolException("状态字段 $key 必须为布尔值")
    }

    private fun optionalBoolean(json: JSONObject, key: String): Boolean? {
        if (!json.has(key) || json.isNull(key)) return null
        return json.opt(key) as? Boolean
            ?: throw HidProtocolException("状态字段 $key 必须为布尔值")
    }

    private fun optionalNonNegativeInt(json: JSONObject, key: String): Int? {
        if (!json.has(key) || json.isNull(key)) return null
        val raw = json.opt(key)
        val parsed = when (raw) {
            is Int -> raw
            is Long -> if (raw in Int.MIN_VALUE..Int.MAX_VALUE) raw.toInt() else -1
            else -> throw HidProtocolException("状态字段 $key 必须为非负整数")
        }
        if (parsed < 0) {
            throw HidProtocolException("状态字段 $key 不能为负数: $parsed")
        }
        return parsed
    }

    fun isReplyFor(line: String, id: Int): Boolean = line.startsWith("$id ")

    /** Reply body after `<id> `, or null when the line is not addressed to [id]. */
    fun replyBody(line: String, id: Int): String? {
        if (!isReplyFor(line, id)) return null
        return line.substring(id.toString().length + 1)
    }

    /** Classifies one reply body into its payload, or throws for `err`/malformed bodies. */
    fun payloadFrom(body: String, line: String): String {
        if (body == "ok") return "ok"
        if (body.startsWith("ok ")) return body.substring(3)
        if (body.startsWith("err")) throw HidProtocolException("固件拒绝指令: $body")
        throw HidProtocolException("意外回复: $line")
    }

    fun replyPayload(line: String, id: Int): String? {
        val body = replyBody(line, id) ?: return null
        return payloadFrom(body, line)
    }
}
