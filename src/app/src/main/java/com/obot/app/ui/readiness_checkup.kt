package com.obot.app.ui

import com.obot.app.agent.VoiceSourceMode
import com.obot.app.bridge.HidMicState
import com.obot.app.voice.VoiceRoutingPolicy

internal enum class ReadinessLightId(val title: String) {
    SCREEN_AND_NOTIFICATION("看屏与通知"),
    BLUETOOTH_PERIPHERAL("蓝牙外设"),
    VOICE_WAKE_AND_TTS("语音唤醒与播报"),
    MODEL_API("大模型接口"),
}

internal enum class ReadinessSeverity(val rank: Int) {
    ERROR(0),
    WARNING(1),
    READY(2),
}

internal enum class QuickFixAction {
    NONE,
    SELF_HEAL_ACCESSIBILITY,
    OPEN_ACCESSIBILITY_SETTINGS,
    REQUEST_NOTIFICATION_PERMISSION,
    OPEN_NOTIFICATION_SETTINGS,
    REQUEST_BLUETOOTH_PERMISSION,
    REQUEST_RECORD_PERMISSION,
    RECONNECT_PERIPHERAL,
    OPEN_BLUETOOTH_SETTINGS,
    OPEN_LOCATION_SETTINGS,
    OPEN_BATTERY_OPTIMIZATION_SETTINGS,
    TEST_OFFLINE_TTS,
    OPEN_TTS_SETTINGS,
    OPEN_AGENT_SETTINGS,
    RESTORE_BACKUP_IN_SETTINGS,
}

internal data class ReadinessInput(
    val accessibilityBound: Boolean = false,
    val accessibilityRegistered: Boolean = false,
    val hasWriteSecureSettings: Boolean = false,
    val notificationPermissionGranted: Boolean = true,
    val notificationsEnabled: Boolean = true,
    val batteryOptimizationIgnored: Boolean = true,
    val bluetoothEnabled: Boolean = true,
    val bluetoothScanGranted: Boolean = true,
    val bluetoothLocationRelevant: Boolean = true,
    val bluetoothLocationServicesEnabled: Boolean = true,
    val bluetoothConnectGranted: Boolean = true,
    val hasBondedPeripheral: Boolean = false,
    val peripheralConnected: Boolean = false,
    val peripheralHidReady: Boolean = false,
    val peripheralSummary: String = "外设未连接",
    val peripheralError: String? = null,
    val blePaired: Boolean? = null,
    val pairingWindowOpen: Boolean? = null,
    val pairingWindowRemainingSec: Int? = null,
    val ttsEngineReady: Boolean = true,
    val chineseOfflineTtsAvailable: Boolean = true,
    val offlineAsrReady: Boolean = false,
    val offlineAsrError: String? = null,
    val activeWakeWord: String = "",
    val wakeWordsCount: Int = 0,
    val wakeCatalogError: String? = null,
    val peripheralMicState: HidMicState = HidMicState.UNKNOWN,
    val voiceSourceMode: VoiceSourceMode = VoiceSourceMode.AUTO,
    val recordAudioGranted: Boolean = true,
    val localStoreHealthy: Boolean = true,
    val localDataError: String? = null,
    val vlmBaseUrlConfigured: Boolean = false,
    val vlmApiKeyConfigured: Boolean = false,
    val vlmModelConfigured: Boolean = false,
    val vlmProfileCount: Int = 1,
    val vlmValidationError: String? = null,
    val vlmProviderLabel: String = "",
    val vlmModelName: String = "",
    /** 极简模式（t0197）：端侧 VLM 与离线 ASR 不适用，不计入异常。 */
    val minimalMode: Boolean = false,
)

internal data class ReadinessLightState(
    val id: ReadinessLightId,
    val title: String,
    val ready: Boolean,
    val severity: ReadinessSeverity,
    val badgeText: String,
    val summary: String,
    val focusItemId: String?,
)

internal data class CheckupItem(
    val id: String,
    val light: ReadinessLightId,
    val title: String,
    val ready: Boolean,
    val severity: ReadinessSeverity,
    val reason: String,
    val fixLabel: String,
    val fixAction: QuickFixAction,
    val focusSection: String? = null,
    /** 极简模式下 VLM/ASR 条目为 false：不计入异常计数，API 同步输出。 */
    val applicable: Boolean = true,
)

internal data class CheckupReport(
    val lights: List<ReadinessLightState>,
    val items: List<CheckupItem>,
    val allReady: Boolean,
    val abnormalCount: Int,
    val overallSummary: String,
) {
    fun light(id: ReadinessLightId): ReadinessLightState = lights.first { it.id == id }
    fun item(id: String): CheckupItem? = items.firstOrNull { it.id == id }

    fun firstBlockerForLaunch(requireBluetoothForGoal: Boolean = false): CheckupItem? {
        // 通知是必选提醒项但不硬卡待命进入（t0179）：未授权时体检仍报错条目，
        // 进入待命的启动门禁不再把 notifications 列为阻断项。
        val candidateIds = buildList {
            add("storage")
            add("accessibility")
            add("vlm_config")
            if (requireBluetoothForGoal) add("bluetooth_permission")
        }
        return candidateIds
            .mapNotNull(::item)
            .firstOrNull { it.applicable && !it.ready }
    }
}

/**
 * 纯就绪诊断与四灯汇聚器：将看屏/通知、蓝牙外设与配对窗、离线语音、大模型/加密存储状态
 * 规整为四项状态灯及「异常置顶 + 一键修复」清单。
 */
internal object ReadinessDiagnostics {
    fun evaluate(input: ReadinessInput): CheckupReport {
        val rawItems = buildList {
            addAll(evaluateStorageAndModelItems(input))
            addAll(evaluateScreenAndNotificationItems(input))
            addAll(evaluatePeripheralItems(input))
            addAll(evaluateVoiceItems(input))
        }
        val indexed = rawItems.mapIndexed { index, item -> index to item }
        val sortedItems = indexed
            .sortedWith(
                compareBy<Pair<Int, CheckupItem>> { it.second.ready }
                    .thenBy { it.second.severity.rank }
                    .thenBy { it.first }
            )
            .map { it.second }

        val lights = ReadinessLightId.entries.map { lightId ->
            buildLightState(lightId, sortedItems.filter { it.light == lightId })
        }
        val abnormalCount = sortedItems.count { it.applicable && !it.ready }
        val allReady = abnormalCount == 0
        val overallSummary = if (allReady) {
            "整机可用：四项核心能力均已就绪"
        } else {
            "发现 $abnormalCount 项待处理，已置顶提示修复入口"
        }
        return CheckupReport(
            lights = lights,
            items = sortedItems,
            allReady = allReady,
            abnormalCount = abnormalCount,
            overallSummary = overallSummary,
        )
    }

    private fun evaluateStorageAndModelItems(input: ReadinessInput): List<CheckupItem> {
        val storageItem = if (!input.localStoreHealthy) {
            CheckupItem(
                id = "storage",
                light = ReadinessLightId.MODEL_API,
                title = "本机加密存储",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = input.localDataError ?: "无法读取本机加密数据，请验证并恢复加密备份",
                fixLabel = "去恢复加密备份",
                fixAction = QuickFixAction.RESTORE_BACKUP_IN_SETTINGS,
                focusSection = SECTION_BACKUP,
            )
        } else {
            CheckupItem(
                id = "storage",
                light = ReadinessLightId.MODEL_API,
                title = "本机加密存储",
                ready = true,
                severity = ReadinessSeverity.READY,
                reason = "系统加密配置与偏好记忆读取正常",
                fixLabel = "",
                fixAction = QuickFixAction.NONE,
            )
        }
        val vlmItem = when {
            !input.localStoreHealthy -> CheckupItem(
                id = "vlm_config",
                light = ReadinessLightId.MODEL_API,
                title = "多模态大模型接口",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "本机存储未恢复前无法加载大模型接口配置",
                fixLabel = "去恢复加密备份",
                fixAction = QuickFixAction.RESTORE_BACKUP_IN_SETTINGS,
                focusSection = SECTION_BACKUP,
            )
            input.minimalMode -> CheckupItem(
                id = "vlm_config",
                light = ReadinessLightId.MODEL_API,
                title = "多模态大模型接口",
                ready = true,
                severity = ReadinessSeverity.READY,
                reason = "极简模式不配置端侧大模型，电脑控制与外设直控不受影响",
                fixLabel = "",
                fixAction = QuickFixAction.NONE,
                applicable = false,
            )
            input.vlmProfileCount == 0 -> CheckupItem(
                id = "vlm_config",
                light = ReadinessLightId.MODEL_API,
                title = "多模态大模型接口",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "尚未添加多模态大模型，请前往设置添加并测试视觉看图能力",
                fixLabel = "去添加模型",
                fixAction = QuickFixAction.OPEN_AGENT_SETTINGS,
                focusSection = SECTION_VLM,
            )
            !input.vlmBaseUrlConfigured || !input.vlmApiKeyConfigured || !input.vlmModelConfigured -> CheckupItem(
                id = "vlm_config",
                light = ReadinessLightId.MODEL_API,
                title = "多模态大模型接口",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "缺少多模态大模型接口地址、API Key 或模型名",
                fixLabel = "去配置大模型",
                fixAction = QuickFixAction.OPEN_AGENT_SETTINGS,
                focusSection = SECTION_VLM,
            )
            input.vlmValidationError != null -> CheckupItem(
                id = "vlm_config",
                light = ReadinessLightId.MODEL_API,
                title = "多模态大模型接口",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "${input.vlmValidationError}，无法发起智能执行",
                fixLabel = "去配置大模型",
                fixAction = QuickFixAction.OPEN_AGENT_SETTINGS,
                focusSection = SECTION_VLM,
            )
            else -> CheckupItem(
                id = "vlm_config",
                light = ReadinessLightId.MODEL_API,
                title = "多模态大模型接口",
                ready = true,
                severity = ReadinessSeverity.READY,
                reason = buildString {
                    append("多模态接口地址、密钥与执行参数配置完整")
                    if (input.vlmProviderLabel.isNotBlank() || input.vlmModelName.isNotBlank()) {
                        append("（")
                        append(listOf(input.vlmProviderLabel, input.vlmModelName).filter { it.isNotBlank() }.joinToString(" · "))
                        append("）")
                    }
                },
                fixLabel = "",
                fixAction = QuickFixAction.NONE,
            )
        }
        return listOf(storageItem, vlmItem)
    }

    private fun evaluateScreenAndNotificationItems(input: ReadinessInput): List<CheckupItem> {
        val accessibilityItem = when {
            input.accessibilityBound -> CheckupItem(
                id = "accessibility",
                light = ReadinessLightId.SCREEN_AND_NOTIFICATION,
                title = "无障碍看屏服务",
                ready = true,
                severity = ReadinessSeverity.READY,
                reason = "欧宝无障碍服务已绑定",
                fixLabel = "",
                fixAction = QuickFixAction.NONE,
            )
            input.hasWriteSecureSettings -> CheckupItem(
                id = "accessibility",
                light = ReadinessLightId.SCREEN_AND_NOTIFICATION,
                title = "无障碍看屏服务",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "无障碍服务未绑定，点击可尝试刷新列表一键自愈重绑",
                fixLabel = "一键恢复看屏",
                fixAction = QuickFixAction.SELF_HEAL_ACCESSIBILITY,
            )
            input.accessibilityRegistered -> CheckupItem(
                id = "accessibility",
                light = ReadinessLightId.SCREEN_AND_NOTIFICATION,
                title = "无障碍看屏服务",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "无障碍已登记但实例未绑定，请进入系统设置关闭后再开启一次",
                fixLabel = "去重开无障碍",
                fixAction = QuickFixAction.OPEN_ACCESSIBILITY_SETTINGS,
            )
            else -> CheckupItem(
                id = "accessibility",
                light = ReadinessLightId.SCREEN_AND_NOTIFICATION,
                title = "无障碍看屏服务",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "尚未开启无障碍看屏权限，无法读取屏幕内容与控件树",
                fixLabel = "去开启无障碍",
                fixAction = QuickFixAction.OPEN_ACCESSIBILITY_SETTINGS,
            )
        }

        val notificationItem = when {
            !input.notificationPermissionGranted -> CheckupItem(
                id = "notifications",
                light = ReadinessLightId.SCREEN_AND_NOTIFICATION,
                title = "待命与停止通知",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "尚未授予通知权限，后台待命无法展示停止快捷入口",
                fixLabel = "允许通知权限",
                fixAction = QuickFixAction.REQUEST_NOTIFICATION_PERMISSION,
            )
            !input.notificationsEnabled -> CheckupItem(
                id = "notifications",
                light = ReadinessLightId.SCREEN_AND_NOTIFICATION,
                title = "待命与停止通知",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "系统通知开关已关闭，请开启应用通知以免后台保活和停止失灵",
                fixLabel = "打开通知设置",
                fixAction = QuickFixAction.OPEN_NOTIFICATION_SETTINGS,
            )
            else -> CheckupItem(
                id = "notifications",
                light = ReadinessLightId.SCREEN_AND_NOTIFICATION,
                title = "待命与停止通知",
                ready = true,
                severity = ReadinessSeverity.READY,
                reason = "待命通知与通知栏停止按钮可用",
                fixLabel = "",
                fixAction = QuickFixAction.NONE,
            )
        }

        val batteryItem = if (!input.batteryOptimizationIgnored) {
            CheckupItem(
                id = "battery_optimization",
                light = ReadinessLightId.SCREEN_AND_NOTIFICATION,
                title = "忽略电池优化（后台保活）",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "尚未加入电池优化白名单，系统可能在后台终止待命服务",
                fixLabel = "加入白名单",
                fixAction = QuickFixAction.OPEN_BATTERY_OPTIMIZATION_SETTINGS,
            )
        } else {
            CheckupItem(
                id = "battery_optimization",
                light = ReadinessLightId.SCREEN_AND_NOTIFICATION,
                title = "忽略电池优化（后台保活）",
                ready = true,
                severity = ReadinessSeverity.READY,
                reason = "已加入电池优化白名单，后台保活不受电量优化终止",
                fixLabel = "",
                fixAction = QuickFixAction.NONE,
            )
        }
        return listOf(accessibilityItem, notificationItem, batteryItem)
    }

    private fun evaluatePeripheralItems(input: ReadinessInput): List<CheckupItem> {
        val bluetoothSwitchItem = if (!input.bluetoothEnabled) {
            CheckupItem(
                id = "bluetooth_switch",
                light = ReadinessLightId.BLUETOOTH_PERIPHERAL,
                title = "手机蓝牙开关",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "手机蓝牙未开启，无法扫描或连接外设，请先开启蓝牙",
                fixLabel = "开启蓝牙",
                fixAction = QuickFixAction.OPEN_BLUETOOTH_SETTINGS,
            )
        } else {
            CheckupItem(
                id = "bluetooth_switch",
                light = ReadinessLightId.BLUETOOTH_PERIPHERAL,
                title = "手机蓝牙开关",
                ready = true,
                severity = ReadinessSeverity.READY,
                reason = "手机蓝牙已开启",
                fixLabel = "",
                fixAction = QuickFixAction.NONE,
            )
        }

        val btScanGranted = input.bluetoothScanGranted
        val btPermissionItem = when {
            !input.bluetoothConnectGranted -> CheckupItem(
                id = "bluetooth_permission",
                light = ReadinessLightId.BLUETOOTH_PERIPHERAL,
                title = "蓝牙附近设备权限",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "未授予附近蓝牙设备连接权限，无法扫描或控制外设",
                fixLabel = "授予蓝牙权限",
                fixAction = QuickFixAction.REQUEST_BLUETOOTH_PERMISSION,
            )
            !btScanGranted -> CheckupItem(
                id = "bluetooth_permission",
                light = ReadinessLightId.BLUETOOTH_PERIPHERAL,
                title = "蓝牙附近设备权限",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "未授予蓝牙扫描权限（${BlePermissions.scanPermissionLabel()}），无法扫描选板",
                fixLabel = "授予蓝牙权限",
                fixAction = QuickFixAction.REQUEST_BLUETOOTH_PERMISSION,
            )
            else -> CheckupItem(
                id = "bluetooth_permission",
                light = ReadinessLightId.BLUETOOTH_PERIPHERAL,
                title = "蓝牙附近设备权限",
                ready = true,
                severity = ReadinessSeverity.READY,
                reason = "附近设备蓝牙权限已开启",
                fixLabel = "",
                fixAction = QuickFixAction.NONE,
            )
        }

        val locationServicesItem = when {
            !input.bluetoothLocationRelevant -> CheckupItem(
                id = "bluetooth_location",
                light = ReadinessLightId.BLUETOOTH_PERIPHERAL,
                title = "系统定位服务（蓝牙扫描）",
                ready = true,
                severity = ReadinessSeverity.READY,
                reason = "当前系统版本蓝牙扫描不依赖定位服务",
                fixLabel = "",
                fixAction = QuickFixAction.NONE,
            )
            !input.bluetoothLocationServicesEnabled -> CheckupItem(
                id = "bluetooth_location",
                light = ReadinessLightId.BLUETOOTH_PERIPHERAL,
                title = "系统定位服务（蓝牙扫描）",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "系统定位服务未开启，Android 11 蓝牙扫描将无结果，请开启定位服务",
                fixLabel = "去开启定位",
                fixAction = QuickFixAction.OPEN_LOCATION_SETTINGS,
            )
            else -> CheckupItem(
                id = "bluetooth_location",
                light = ReadinessLightId.BLUETOOTH_PERIPHERAL,
                title = "系统定位服务（蓝牙扫描）",
                ready = true,
                severity = ReadinessSeverity.READY,
                reason = "系统定位服务已开启，蓝牙扫描可用",
                fixLabel = "",
                fixAction = QuickFixAction.NONE,
            )
        }

        val linkItem = when {
            input.peripheralConnected && input.blePaired != false && !input.peripheralHidReady -> CheckupItem(
                id = "peripheral_link",
                light = ReadinessLightId.BLUETOOTH_PERIPHERAL,
                title = "外设连接与配对窗",
                ready = false,
                severity = ReadinessSeverity.WARNING,
                reason = "控制通道已连，但系统蓝牙输入通道未就绪（请点击恢复输入，或在系统蓝牙设置确认已开启「输入设备」）",
                fixLabel = "恢复蓝牙输入",
                fixAction = QuickFixAction.RECONNECT_PERIPHERAL,
            )
            input.peripheralConnected && input.blePaired != false -> CheckupItem(
                id = "peripheral_link",
                light = ReadinessLightId.BLUETOOTH_PERIPHERAL,
                title = "外设连接与配对窗",
                ready = true,
                severity = ReadinessSeverity.READY,
                reason = buildString {
                    append(input.peripheralSummary)
                    if (input.blePaired == true) append(" · 主人已绑定")
                },
                fixLabel = "",
                fixAction = QuickFixAction.NONE,
            )
            !input.bluetoothConnectGranted -> CheckupItem(
                id = "peripheral_link",
                light = ReadinessLightId.BLUETOOTH_PERIPHERAL,
                title = "外设连接与配对窗",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "请先授予附近蓝牙设备权限后再建立外设连接",
                fixLabel = "授予蓝牙权限",
                fixAction = QuickFixAction.REQUEST_BLUETOOTH_PERMISSION,
            )
            input.blePaired == false && input.pairingWindowOpen == false -> CheckupItem(
                id = "peripheral_link",
                light = ReadinessLightId.BLUETOOTH_PERIPHERAL,
                title = "外设连接与配对窗",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "外设未绑定，请让外设通电并完成系统蓝牙配对",
                fixLabel = "去蓝牙配对",
                fixAction = QuickFixAction.OPEN_BLUETOOTH_SETTINGS,
            )
            input.blePaired == false && input.pairingWindowOpen == true -> CheckupItem(
                id = "peripheral_link",
                light = ReadinessLightId.BLUETOOTH_PERIPHERAL,
                title = "外设连接与配对窗",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "外设配对窗开放中，请在系统蓝牙完成配对后重连",
                fixLabel = "去蓝牙配对",
                fixAction = QuickFixAction.OPEN_BLUETOOTH_SETTINGS,
            )
            !input.hasBondedPeripheral -> CheckupItem(
                id = "peripheral_link",
                light = ReadinessLightId.BLUETOOTH_PERIPHERAL,
                title = "外设连接与配对窗",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "系统蓝牙未配对 obot 设备（外设通电后可直接配对）",
                fixLabel = "去蓝牙配对",
                fixAction = QuickFixAction.OPEN_BLUETOOTH_SETTINGS,
            )
            !input.peripheralError.isNullOrBlank() -> CheckupItem(
                id = "peripheral_link",
                light = ReadinessLightId.BLUETOOTH_PERIPHERAL,
                title = "外设连接与配对窗",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "${input.peripheralError}（若已换机，长按外设按键 8 秒可清主人重开配对窗）",
                fixLabel = "重连外设",
                fixAction = QuickFixAction.RECONNECT_PERIPHERAL,
            )
            else -> CheckupItem(
                id = "peripheral_link",
                light = ReadinessLightId.BLUETOOTH_PERIPHERAL,
                title = "外设连接与配对窗",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "已存在蓝牙配对，外设尚未连接控制通道",
                fixLabel = "立即重连外设",
                fixAction = QuickFixAction.RECONNECT_PERIPHERAL,
            )
        }
        return listOf(bluetoothSwitchItem, btPermissionItem, locationServicesItem, linkItem)
    }

    private fun evaluateVoiceItems(input: ReadinessInput): List<CheckupItem> {
        val ttsItem = when {
            !input.ttsEngineReady -> CheckupItem(
                id = "offline_tts",
                light = ReadinessLightId.VOICE_WAKE_AND_TTS,
                title = "离线中文语音播报",
                ready = false,
                severity = ReadinessSeverity.WARNING,
                reason = "系统语音合成引擎未就绪，请检查系统默认文字转语音引擎",
                fixLabel = "去语音设置",
                fixAction = QuickFixAction.OPEN_TTS_SETTINGS,
            )
            !input.chineseOfflineTtsAvailable -> CheckupItem(
                id = "offline_tts",
                light = ReadinessLightId.VOICE_WAKE_AND_TTS,
                title = "离线中文语音播报",
                ready = false,
                severity = ReadinessSeverity.ERROR,
                reason = "缺少离线中文语音包，无网络环境下无法语音播报与反问",
                fixLabel = "下载语音包",
                fixAction = QuickFixAction.OPEN_TTS_SETTINGS,
            )
            else -> CheckupItem(
                id = "offline_tts",
                light = ReadinessLightId.VOICE_WAKE_AND_TTS,
                title = "离线中文语音播报",
                ready = true,
                severity = ReadinessSeverity.READY,
                reason = "离线中文语音包已就绪，可随时试播检验",
                fixLabel = "试播离线语音",
                fixAction = QuickFixAction.TEST_OFFLINE_TTS,
            )
        }

        val phoneMicMode = VoiceRoutingPolicy.usePhoneMic(
            input.voiceSourceMode,
            input.peripheralConnected,
            input.peripheralMicState,
        )
        val phoneMicDeniedItem = phoneMicDeniedItem(input, phoneMicMode)
        val peripheralOnlyItem = peripheralMicOnlyItem(input)
        val asrAndWakeItem = when {
            // 非极简双故障格（离线模型缺失 + 手机麦缺权）保持既有次序：模型错误优先（f0005）。
            !input.minimalMode && !input.offlineAsrReady -> asrModelMissingItem(input)
            phoneMicDeniedItem != null -> phoneMicDeniedItem
            peripheralOnlyItem != null -> peripheralOnlyItem
            input.minimalMode -> CheckupItem(
                id = "asr_and_wake",
                light = ReadinessLightId.VOICE_WAKE_AND_TTS,
                title = "离线语音识别与收音",
                ready = true,
                severity = ReadinessSeverity.READY,
                reason = "极简模式不下载离线语音模型，收音按当前语音源路由",
                fixLabel = "",
                fixAction = QuickFixAction.NONE,
                applicable = false,
            )
            phoneMicMode -> phoneMicReadyItem(input)
            !input.wakeCatalogError.isNullOrBlank() -> CheckupItem(
                id = "asr_and_wake",
                light = ReadinessLightId.VOICE_WAKE_AND_TTS,
                title = "离线语音识别与收音",
                ready = false,
                severity = ReadinessSeverity.WARNING,
                reason = input.wakeCatalogError,
                fixLabel = "去设置查唤醒词",
                fixAction = QuickFixAction.OPEN_AGENT_SETTINGS,
                focusSection = SECTION_PERIPHERAL,
            )
            input.peripheralConnected && input.wakeWordsCount == 0 -> CheckupItem(
                id = "asr_and_wake",
                light = ReadinessLightId.VOICE_WAKE_AND_TTS,
                title = "离线语音识别与收音",
                ready = false,
                severity = ReadinessSeverity.WARNING,
                reason = "外设已连接但未读到板载唤醒词清单",
                fixLabel = "重连读唤醒词",
                fixAction = QuickFixAction.RECONNECT_PERIPHERAL,
            )
            else -> CheckupItem(
                id = "asr_and_wake",
                light = ReadinessLightId.VOICE_WAKE_AND_TTS,
                title = "离线语音识别与收音",
                ready = true,
                severity = ReadinessSeverity.READY,
                reason = buildString {
                    append("内置离线语音模型已就绪")
                    if (input.activeWakeWord.isNotBlank()) {
                        append(" · 唤醒词 ${WakeWordLabels.displayName(input.activeWakeWord)}")
                    }
                },
                fixLabel = "",
                fixAction = QuickFixAction.NONE,
            )
        }
        return listOf(ttsItem, asrAndWakeItem)
    }

    /** 强制手机麦且未授录音权限时的条目（与离线模型无关，极简模式亦适用）。 */
    private fun phoneMicDeniedItem(input: ReadinessInput, phoneMicMode: Boolean): CheckupItem? =
        if (phoneMicMode && input.voiceSourceMode == VoiceSourceMode.PHONE && !input.recordAudioGranted) {
            CheckupItem(
                id = "asr_and_wake",
                light = ReadinessLightId.VOICE_WAKE_AND_TTS,
                title = "离线语音识别与收音",
                ready = false,
                severity = ReadinessSeverity.WARNING,
                reason = "已强制使用手机麦克风，但尚未授予录音权限",
                fixLabel = "请求麦克风权限",
                fixAction = QuickFixAction.REQUEST_RECORD_PERMISSION,
            )
        } else {
            null
        }

    /** 离线语音模型未就绪条目（非极简时优先于手机麦缺权，保持既有严重度）。 */
    private fun asrModelMissingItem(input: ReadinessInput): CheckupItem = CheckupItem(
        id = "asr_and_wake",
        light = ReadinessLightId.VOICE_WAKE_AND_TTS,
        title = "离线语音识别与收音",
        ready = false,
        severity = ReadinessSeverity.ERROR,
        reason = input.offlineAsrError ?: "内置离线语音模型资产未就绪，语音提问无法转写",
        fixLabel = "",
        fixAction = QuickFixAction.NONE,
    )

    /** 强制外设麦但外设无板载麦时的条目（与离线模型无关，极简模式亦适用）。 */
    private fun peripheralMicOnlyItem(input: ReadinessInput): CheckupItem? =
        if (
            input.voiceSourceMode == VoiceSourceMode.PERIPHERAL &&
            input.peripheralConnected &&
            input.peripheralMicState == HidMicState.ABSENT
        ) {
            CheckupItem(
                id = "asr_and_wake",
                light = ReadinessLightId.VOICE_WAKE_AND_TTS,
                title = "离线语音识别与收音",
                ready = false,
                severity = ReadinessSeverity.WARNING,
                reason = "当前外设无板载麦，强制外设麦不可用；请改为自动跟随或使用手机麦",
                fixLabel = "去切换收音源",
                fixAction = QuickFixAction.OPEN_AGENT_SETTINGS,
                focusSection = SECTION_PERIPHERAL,
            )
        } else {
            null
        }

    /** 手机麦路由就绪条目（文案按板载麦强制手机麦/无外接麦两态）。 */
    private fun phoneMicReadyItem(input: ReadinessInput): CheckupItem = CheckupItem(
        id = "asr_and_wake",
        light = ReadinessLightId.VOICE_WAKE_AND_TTS,
        title = "离线语音识别与收音",
        ready = true,
        severity = ReadinessSeverity.READY,
        reason = buildString {
            if (input.peripheralConnected && input.peripheralMicState == HidMicState.READY) {
                append("已连接板载麦，当前强制使用手机麦克风：短按开发板按键或点击胶囊短时收音")
            } else {
                append("无外接麦：短按开发板按键或点击胶囊用手机麦短时收音")
            }
            if (!input.recordAudioGranted) append("，首次触发时申请录音权限")
        },
        fixLabel = "",
        fixAction = QuickFixAction.NONE,
    )

    private fun buildLightState(
        id: ReadinessLightId,
        items: List<CheckupItem>,
    ): ReadinessLightState {
        val firstAbnormal = items.firstOrNull { it.applicable && !it.ready }
        val ready = firstAbnormal == null
        val severity = firstAbnormal?.severity ?: ReadinessSeverity.READY
        val badgeText = if (ready) "已就绪" else "待处理"
        val summary = firstAbnormal?.title ?: (items.firstOrNull()?.reason ?: "已就绪")
        val focusItemId = firstAbnormal?.id ?: items.firstOrNull()?.id
        return ReadinessLightState(
            id = id,
            title = id.title,
            ready = ready,
            severity = severity,
            badgeText = badgeText,
            summary = summary,
            focusItemId = focusItemId,
        )
    }

    const val SECTION_VLM = "vlm"
    const val SECTION_PERIPHERAL = "peripheral"
    const val SECTION_STANDBY = "standby"
    const val SECTION_BACKUP = "backup"
}

/**
 * 「电脑控制」就绪判定：外部 Agent 自带决策模型，只需无障碍看屏与已连外设两条硬前提。
 * 端侧 VLM 配置与外设口令都不参与判定（免口令绑板 + 零 VLM 也应判定就绪）。
 */
internal object ComputerControlReadiness {
    fun blocker(accessibilityBound: Boolean, peripheralConnected: Boolean): String? = when {
        !accessibilityBound -> "无障碍看屏服务未绑定"
        !peripheralConnected -> "外设未连接"
        else -> null
    }

    fun isReady(accessibilityBound: Boolean, peripheralConnected: Boolean): Boolean =
        blocker(accessibilityBound, peripheralConnected) == null
}
