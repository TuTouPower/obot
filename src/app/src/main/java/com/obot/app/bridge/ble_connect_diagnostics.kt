package com.obot.app.bridge

/** BLE GATT 连接失败阶段；用于区分未配对/未上电与 HID 已连但私有 GATT 卡死。 */
enum class BleGattConnectFailure {
    CONNECT_FAILED,
    CONNECT_TIMEOUT,
    DISCONNECTED,
    MTU_FAILED,
    MTU_TIMEOUT,
    SERVICE_DISCOVERY_FAILED,
    SERVICE_DISCOVERY_TIMEOUT,
    GATT_SETUP_FAILED,
    GATT_SETUP_TIMEOUT,
}

/** 连接流程阶段，超时归因到对应 ATT 阶段而非笼统「未连接」。 */
enum class BleGattConnectPhase {
    IDLE,
    WAITING_CONNECT,
    WAITING_MTU,
    WAITING_SERVICES,
    WAITING_DESCRIPTOR,
    READY,
}

internal fun classifyGattConnectTimeout(phase: BleGattConnectPhase): BleGattConnectFailure = when (phase) {
    BleGattConnectPhase.WAITING_CONNECT -> BleGattConnectFailure.CONNECT_TIMEOUT
    BleGattConnectPhase.WAITING_MTU -> BleGattConnectFailure.MTU_TIMEOUT
    BleGattConnectPhase.WAITING_SERVICES -> BleGattConnectFailure.SERVICE_DISCOVERY_TIMEOUT
    BleGattConnectPhase.WAITING_DESCRIPTOR -> BleGattConnectFailure.GATT_SETUP_TIMEOUT
    BleGattConnectPhase.IDLE, BleGattConnectPhase.READY -> BleGattConnectFailure.CONNECT_FAILED
}

/**
 * 记录连续「系统 HID 已挂载且私有 GATT MTU 超时」次数并生成用户可见诊断。
 * 非 MTU 超时、成功连接或手动断开都会清零，避免把临时丢包误报为协议栈卡死。
 */
class PeripheralConnectFailureTracker(
    private val hidInputMounted: () -> Boolean,
    private val persistentThreshold: Int = DEFAULT_PERSISTENT_THRESHOLD,
) {
    var consecutiveMtuTimeouts: Int = 0
        private set

    val isPersistentMtuTimeout: Boolean
        get() = consecutiveMtuTimeouts >= persistentThreshold

    /** 只要出现已挂载 MTU 超时，即进入低频有界退避；普通断链维持原序列。 */
    val usesMtuTimeoutBackoff: Boolean
        get() = consecutiveMtuTimeouts > 0

    /** 返回针对该失败的明确诊断；非 HID 已连的 MTU 超时返回 null 以沿用原有提示。 */
    fun onConnectFailure(failure: BleGattConnectFailure?): String? {
        if (failure == BleGattConnectFailure.MTU_TIMEOUT && hidInputMounted()) {
            consecutiveMtuTimeouts++
            return if (isPersistentMtuTimeout) {
                PERSISTENT_MTU_TIMEOUT_MESSAGE
            } else {
                FIRST_MTU_TIMEOUT_MESSAGE
            }
        }
        consecutiveMtuTimeouts = 0
        return null
    }

    fun onConnectSuccess() = reset()

    fun onManualDisconnect() = reset()

    fun reset() {
        consecutiveMtuTimeouts = 0
    }

    companion object {
        const val DEFAULT_PERSISTENT_THRESHOLD = 2
        const val FIRST_MTU_TIMEOUT_MESSAGE =
            "外设蓝牙控制通道响应超时，正在重试；若持续失败请断电重启外设"
        const val PERSISTENT_MTU_TIMEOUT_MESSAGE = "外设蓝牙异常，请断电重启外设"
    }
}

/** 连接失败用户提示：诊断命中优先，否则保持原有配对/指定目标未见文案。 */
internal fun peripheralConnectErrorMessage(
    targetAddress: String?,
    diagnosed: String?,
): String = diagnosed ?: if (targetAddress != null) {
    "未找到已配对的目标板 $targetAddress，请重新扫码或先完成系统蓝牙配对"
} else {
    "请先在系统蓝牙中配对 obot 设备并确保外设上电"
}
