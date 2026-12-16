package com.obot.app.executor

import com.obot.app.bridge.BleHidClient
import com.obot.app.bridge.HidMode
import com.obot.app.bridge.HidProtocol
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

class ExecutorAborted(message: String) : Exception(message)

/** 当前路径或已连接固件不支持该动作（类型化拒绝，如 ble_rel pinch / 旧固件无 pinch）。 */
class ActionUnsupportedException(message: String) : Exception(message)

data class ExecutorConfig(
    val width: Int = 1080,
    val height: Int = 2400,
    val gain: Double = 2.04167,
    val axisStep: Int = 4,
    val diagStep: Int = 2,
    val maxAxisChunk: Int = 600,
    val maxDiagChunk: Int = 300,
    val maxSteps: Int = 400,
)

/**
 * 三路径统一执行器：
 * - 有线连接优先使用 USB 绝对直点（`USB_ABS`）；
 * - 蓝牙无线默认优先使用蓝牙绝对触控（`BLE_ABS`），并在首轮通过能力探测验证当前已连接外设；
 * - 探测确认不响应或用户手动切回相对模式时，切回蓝牙相对鼠标步进（`BLE_REL`）并按设备持久化偏好。
 * 所有指针动作强制校验固件 `path_guard=true` 并以 `in_mode` 下发；屏幕几何变更或路径切换均清空相对光标记忆并调用固件 `home` 归零。
 */
class PointerExecutor(
    private val client: BleHidClient,
    private val config: ExecutorConfig = ExecutorConfig(),
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val preferenceStore: BlePointerPreferenceStore? = null,
    private val deviceKey: String = SharedPrefsBlePointerPreferenceStore.DEFAULT_DEVICE_KEY,
    private val bleAbsProbe: BleAbsProbe? = null,
    private val screenSizeProvider: () -> Pair<Int, Int> = { config.width to config.height },
    private val systemBleHidReadyProvider: () -> Boolean,
) {
    private var cursorCounts: Pair<Int, Int>? = null
    private var lastEffectiveMode: HidMode? = null
    private var lastScreenSize: Pair<Int, Int>? = null
    private var lastDisconnectCount = client.disconnectCount
    private var steps = 0
    private var gestureEpoch = 0
    private var guardedMode: HidMode? = null

    fun tap(nx: Int, ny: Int) = withMode { mode ->
        if (isAbsolute(mode)) {
            sendPointer("tap ${HidProtocol.axis(nx)} ${HidProtocol.axis(ny)}")
        } else {
            moveTo(nx, ny)
            sendPointer("click")
        }
    }

    fun longPress(nx: Int, ny: Int, ms: Int) = withMode { mode ->
        if (isAbsolute(mode)) {
            sendPointer("hold ${HidProtocol.axis(nx)} ${HidProtocol.axis(ny)} $ms")
        } else {
            moveTo(nx, ny)
            sendPointer("press")
            sleeper(ms.toLong())
            sendPointer("release")
        }
    }

    fun swipe(nx1: Int, ny1: Int, nx2: Int, ny2: Int, durationMs: Int) = withMode { mode ->
        if (isAbsolute(mode)) {
            sendPointer(
                "swipe ${HidProtocol.axis(nx1)} ${HidProtocol.axis(ny1)} " +
                    "${HidProtocol.axis(nx2)} ${HidProtocol.axis(ny2)} $durationMs"
            )
        } else {
            moveTo(nx1, ny1)
            val target = targetCounts(nx2, ny2)
            val current = cursorCounts!!
            sendPointer("press")
            moveDiagonal(target.first - current.first, target.second - current.second)
            cursorCounts = target
            sleeper(durationMs.toLong())
            sendPointer("release")
        }
    }

    /**
     * 双指缩放：仅绝对触控路径（双触点 MT 报告）；`in` 由宽向内收拢缩小内容，
     * `out` 由基准向外张开放大内容。ble_rel 单指针鼠标无双触点概念，类型化拒绝；
     * 旧固件回 `err unknown command` 时同样映射为不支持，绝不静默吞掉。
     */
    fun pinch(nx: Int, ny: Int, directionIn: Boolean, magnitude: String) {
        val geometry = pinchGeometry(HidProtocol.axis(nx), directionIn, magnitude)
        try {
            withMode { mode ->
                if (!isAbsolute(mode)) {
                    throw ActionUnsupportedException(
                        "pinch 在相对鼠标路径（ble_rel）不支持：双指缩放需绝对多点触控路径",
                    )
                }
                sendPointer(
                    "pinch ${geometry.centerAxis} ${HidProtocol.axis(ny)} " +
                        "${geometry.halfStart} ${geometry.halfEnd} ${geometry.durationMs}",
                )
            }
        } catch (error: ExecutorAborted) {
            if (error.message?.contains("unknown command") == true) {
                throw ActionUnsupportedException("已连接固件不支持 pinch 指令，请升级固件至内置版本")
            }
            throw error
        }
    }

    /**
     * 双指缩放几何（轴单位 0..32767）：
     * - `in`（缩小内容）：由较宽间距向内收拢（`halfStart > halfEnd`）；
     * - `out`（放大内容）：由基准间距向外张开（`halfEnd > halfStart`）。
     * 中心先钳制到左右各留 [EDGE_SAFE_MARGIN_AXIS] 安全边距且能容纳最大半间距的区间，
     * 保证固件 `constrain(cx ± half, 0, FULL)` 后起终点双指跨度均高于 27mm 门槛，
     * 触点不落入系统左右边缘手势热区（t0231）。
     */
    internal fun pinchGeometry(centerAxis: Int, directionIn: Boolean, magnitude: String): PinchGeometry =
        geometryForPinch(centerAxis, directionIn, magnitude)



    /** 双击：两次物理点击，间隔可调；急停在间隔内即时中断（轮询 stopEpoch）。 */
    fun doubleTap(nx: Int, ny: Int, intervalMs: Int) {
        withMode { mode ->
            tapOnce(mode, nx, ny)
            sleepCheckingStop(intervalMs.toLong())
            tapOnce(mode, nx, ny)
        }
    }

    private fun tapOnce(mode: HidMode, nx: Int, ny: Int) {
        if (isAbsolute(mode)) {
            sendPointer("tap ${HidProtocol.axis(nx)} ${HidProtocol.axis(ny)}")
        } else {
            moveTo(nx, ny)
            sendPointer("click")
        }
    }

    /**
     * 精准拖拽：绝对路径下发固件单条 `drag`（驻留拾取→不抬指移动→释放）；
     * ble_rel 本地实现 press→驻留→分段匀速 move→release，全程不抬指。
     */
    fun drag(nx1: Int, ny1: Int, nx2: Int, ny2: Int, holdMs: Int, durationMs: Int) {
        try {
            withMode { mode ->
                if (isAbsolute(mode)) {
                    sendPointer(
                        "drag ${HidProtocol.axis(nx1)} ${HidProtocol.axis(ny1)} " +
                            "${HidProtocol.axis(nx2)} ${HidProtocol.axis(ny2)} $holdMs $durationMs",
                    )
                } else {
                    moveTo(nx1, ny1)
                    sendPointer("press")
                    sleepCheckingStop(holdMs.toLong())
                    val target = targetCounts(nx2, ny2)
                    val current = cursorCounts!!
                    val segments = maxOf(
                        ceil(abs(target.first - current.first).toDouble() / config.maxDiagChunk).toInt(),
                        ceil(abs(target.second - current.second).toDouble() / config.maxDiagChunk).toInt(),
                    ).coerceAtLeast(1)
                    val segmentSleepMs = (durationMs / segments).coerceAtLeast(1)
                    var sentX = 0
                    var sentY = 0
                    for (index in 1..segments) {
                        val nextX = ((target.first - current.first).toDouble() * index / segments).roundToInt()
                        val nextY = ((target.second - current.second).toDouble() * index / segments).roundToInt()
                        sendMove(nextX - sentX, nextY - sentY, config.diagStep)
                        sentX = nextX
                        sentY = nextY
                        if (index < segments) sleepCheckingStop(segmentSleepMs.toLong())
                    }
                    cursorCounts = target
                    sleepCheckingStop(60)
                    sendPointer("release")
                }
            }
        } catch (error: ExecutorAborted) {
            if (error.message?.contains("unknown command") == true) {
                throw ActionUnsupportedException("已连接固件不支持 drag 指令，请升级固件至内置版本")
            }
            throw error
        }
    }

    private fun sleepCheckingStop(ms: Long) {
        var remaining = ms
        while (remaining > 0) {
            if (client.stopEpoch != gestureEpoch) throw ExecutorAborted("执行被停止中断")
            val slice = minOf(remaining, 20L)
            sleeper(slice)
            remaining -= slice
        }
        if (client.stopEpoch != gestureEpoch) throw ExecutorAborted("执行被停止中断")
    }

    internal data class PinchGeometry(
        val centerAxis: Int,
        val halfStart: Int,
        val halfEnd: Int,
        val durationMs: Int,
    )

    internal companion object {
        private const val AXIS_FULL = 32_767

        /**
         * 左右安全边距约 28dp（1080px 屏约 79px），既避开系统边缘返回热区，
         * 也保证触点落在页面 24dp 内边距之内（t0241 魅族 20 左边缘实测修正）。
         */
        const val EDGE_SAFE_MARGIN_AXIS = 2_400
        const val MAX_PINCH_HALF = 12_000
        const val MIN_SCALE_SPAN_AXIS = 15_000

        internal fun geometryForPinch(
            centerAxis: Int,
            directionIn: Boolean,
            magnitude: String,
        ): PinchGeometry {
            val normalized = magnitude.trim().lowercase()
            val durationMs = when (normalized) {
                "short" -> 300
                "long" -> 600
                else -> throw ActionUnsupportedException("pinch magnitude 仅支持 short|long：$magnitude")
            }
            // 以最大半间距统一钳制中心，确保任意档位触点远离左右系统手势热区。
            val minCenter = EDGE_SAFE_MARGIN_AXIS + MAX_PINCH_HALF
            val maxCenter = AXIS_FULL - EDGE_SAFE_MARGIN_AXIS - MAX_PINCH_HALF
            val safeCenter = centerAxis.coerceIn(minCenter, maxCenter)
            val (halfStart, halfEnd) = if (directionIn) {
                when (normalized) {
                    "short" -> 12_000 to 8_500
                    else -> 12_000 to 7_600
                }
            } else {
                // Android ScaleGestureDetector 起手需先越过约 1500 轴单位跨度容差，
                // out 档位据此预留起手跨度，确保真机累计倍率 short >= 1.25 且 long > short（t0241）。
                when (normalized) {
                    "short" -> 7_500 to 10_800
                    else -> 7_500 to 12_000
                }
            }
            return PinchGeometry(safeCenter, halfStart, halfEnd, durationMs)
        }
    }

    private fun isAbsolute(mode: HidMode): Boolean =
        mode == HidMode.USB_ABS || mode == HidMode.BLE_ABS

    private inline fun withMode(action: (HidMode) -> Unit) {
        gestureEpoch = client.stopEpoch
        val status = try {
            client.statusInfo()
        } catch (error: Exception) {
            safeRelease()
            throw ExecutorAborted("状态读取失败，拒绝动作: ${error.message}")
        }
        if (status.mode == HidMode.UNKNOWN) {
            safeRelease()
            throw ExecutorAborted("未知执行模式，拒绝动作")
        }
        if (!status.pathGuard) {
            safeRelease()
            throw ExecutorAborted("外设固件不支持路径保护，拒绝执行")
        }
        val sysOk = status.mode == HidMode.USB_ABS || systemBleHidReadyProvider()
        if (!status.hidReady || !sysOk) {
            safeRelease()
            throw ExecutorAborted("外设输入通道未就绪（ble=${status.bleState}, usb=${status.usbState}），拒绝执行")
        }
        steps = 0
        try {
            val effectiveMode = resolveEffectiveMode(status.mode, status.bleAbsCapable)
            val currentScreen = currentScreenSize()
            if (status.mode != lastEffectiveMode || effectiveMode != lastEffectiveMode ||
                isAbsolute(effectiveMode) || lastDisconnectCount != client.disconnectCount ||
                lastScreenSize != currentScreen
            ) {
                cursorCounts = null
            }
            lastEffectiveMode = effectiveMode
            lastScreenSize = currentScreen
            lastDisconnectCount = client.disconnectCount
            guardedMode = effectiveMode
            action(effectiveMode)
        } catch (error: ActionUnsupportedException) {
            safeRelease()
            throw error
        } catch (error: ExecutorAborted) {
            safeRelease()
            throw error
        } catch (error: Exception) {
            safeRelease()
            throw ExecutorAborted("执行失败: ${error.message}")
        } finally {
            guardedMode = null
        }
    }

    private fun currentScreenSize(): Pair<Int, Int> {
        val (w, h) = screenSizeProvider()
        if (w <= 0 || h <= 0) {
            throw ExecutorAborted("当前屏幕尺寸无效: ${w}x${h}")
        }
        return w to h
    }

    private fun resolveEffectiveMode(reported: HidMode, bleAbsCapable: Boolean): HidMode {
        if (reported == HidMode.USB_ABS) return reported

        return when (preferenceStore?.loadPolicy() ?: BlePointerPolicy.AUTO) {
            BlePointerPolicy.FORCE_REL -> switchToBleRel(reported)
            BlePointerPolicy.FORCE_ABS -> {
                if (reported == HidMode.BLE_ABS) return reported
                if (!bleAbsCapable) throw ExecutorAborted("当前外设固件不支持蓝牙绝对触控")
                val actual = switchBleMode("abs")
                if (actual == HidMode.BLE_REL) throw ExecutorAborted("当前蓝牙触控报告不可用")
                actual
            }
            BlePointerPolicy.AUTO -> resolveAutoBleMode(reported, bleAbsCapable)
        }
    }

    private fun resolveAutoBleMode(reported: HidMode, bleAbsCapable: Boolean): HidMode {
        if (!bleAbsCapable && reported != HidMode.BLE_ABS) return reported

        val outcome = preferenceStore?.loadDeviceProbe(deviceKey) ?: BleAbsProbeOutcome.UNKNOWN
        return when (outcome) {
            BleAbsProbeOutcome.UNSUPPORTED -> switchToBleRel(reported)
            BleAbsProbeOutcome.SUPPORTED ->
                if (reported == HidMode.BLE_ABS) reported else switchBleMode("abs")
            BleAbsProbeOutcome.UNKNOWN -> {
                val probe = bleAbsProbe ?: return reported
                val supported = probe.verifyBleAbs(client)
                if (!supported) {
                    val postProbeStatus = client.statusInfo()
                    val postSysOk = postProbeStatus.mode == HidMode.USB_ABS || systemBleHidReadyProvider()
                    if (!postProbeStatus.hidReady || !postProbeStatus.bleHidReady || !postSysOk) {
                        throw ExecutorAborted("蓝牙输入通道未就绪（ble=${postProbeStatus.bleState}），放弃能力探测")
                    }
                    val actual = switchToBleRel(postProbeStatus.mode)
                    if (actual == HidMode.BLE_REL) {
                        preferenceStore?.saveDeviceProbe(deviceKey, BleAbsProbeOutcome.UNSUPPORTED)
                    }
                    return actual
                }
                val actual = if (reported == HidMode.BLE_ABS) reported else switchBleMode("abs")
                if (actual == HidMode.BLE_ABS) {
                    preferenceStore?.saveDeviceProbe(deviceKey, BleAbsProbeOutcome.SUPPORTED)
                }
                actual
            }
        }
    }

    private fun switchToBleRel(current: HidMode): HidMode =
        if (current == HidMode.BLE_ABS) switchBleMode("rel") else current

    private fun switchBleMode(mode: String): HidMode {
        client.sendInGesture("ble_mode $mode", gestureEpoch)
        val actualStatus = client.statusInfo()
        if (actualStatus.mode == HidMode.UNKNOWN || !actualStatus.pathGuard) {
            throw ExecutorAborted("模式切换后无法确认路径保护状态")
        }
        return actualStatus.mode
    }

    private fun targetCounts(nx: Int, ny: Int): Pair<Int, Int> {
        val (screenW, screenH) = lastScreenSize ?: currentScreenSize()
        val x = HidProtocol.axis(nx).toDouble() / 32767.0 * screenW / config.gain
        val y = HidProtocol.axis(ny).toDouble() / 32767.0 * screenH / config.gain
        val maxX = (screenW / config.gain).roundToInt()
        val maxY = (screenH / config.gain).roundToInt()
        return Pair(x.roundToInt().coerceIn(0, maxX), y.roundToInt().coerceIn(0, maxY))
    }

    private fun moveTo(nx: Int, ny: Int) {
        val target = targetCounts(nx, ny)
        if (cursorCounts == null) home()
        val current = cursorCounts!!
        moveAxis(target.first - current.first, target.second - current.second)
        cursorCounts = target
    }

    private fun home() {
        sendPointer("home")
        cursorCounts = Pair(0, 0)
    }

    private fun moveAxis(dx: Int, dy: Int) {
        moveOneAxis("x", dx)
        moveOneAxis("y", dy)
    }

    private fun moveOneAxis(name: String, delta: Int) {
        var remaining = delta
        while (remaining != 0) {
            val chunk = remaining.coerceIn(-config.maxAxisChunk, config.maxAxisChunk)
            if (name == "x") {
                sendMove(chunk, 0, config.axisStep)
            } else {
                sendMove(0, chunk, config.axisStep)
            }
            remaining -= chunk
        }
    }

    private fun moveDiagonal(dx: Int, dy: Int) {
        if (dx == 0 || dy == 0) {
            moveAxis(dx, dy)
            return
        }
        val segments = maxOf(
            ceil(abs(dx).toDouble() / config.maxDiagChunk).toInt(),
            ceil(abs(dy).toDouble() / config.maxDiagChunk).toInt(),
        ).coerceAtLeast(1)
        var sentX = 0
        var sentY = 0
        for (index in 1..segments) {
            val nextX = (dx.toDouble() * index / segments).roundToInt()
            val nextY = (dy.toDouble() * index / segments).roundToInt()
            sendMove(nextX - sentX, nextY - sentY, config.diagStep)
            sentX = nextX
            sentY = nextY
        }
    }

    private fun sendMove(dx: Int, dy: Int, step: Int) {
        if (steps >= config.maxSteps) {
            throw ExecutorAborted("相对移动步数超限（上限 ${config.maxSteps}）")
        }
        sendPointer("move $dx $dy $step")
        steps++
    }

    private fun sendPointer(command: String) {
        val mode = guardedMode ?: throw ExecutorAborted("缺少路径保护模式，拒绝发送指针指令")
        client.sendInGesture("in_mode ${mode.name.lowercase()} $command", gestureEpoch)
    }

    private fun safeRelease() {
        cursorCounts = null
        try {
            client.send("release")
        } catch (_: Exception) {
            // 断连或队列异常时尽力释放，原始失败保持可见。
        }
    }
}
