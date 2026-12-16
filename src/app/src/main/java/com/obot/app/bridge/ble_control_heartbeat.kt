package com.obot.app.bridge

import android.util.Log

/**
 * 已认证 GATT 会话的低频活性心跳：周期向固件发送 `ping`，让固件的 BLE 链路看门狗
 * 能区分「私有 GATT 正常空闲」与「HID ACL 存活但私有 GATT 卡死」。
 */
internal class BleControlHeartbeat(
    private val intervalMs: Long,
    private val isActive: () -> Boolean,
    private val sendPing: () -> Unit,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val warnLogger: (String) -> Unit = { message -> Log.w(TAG, message) },
    private val infoLogger: (String) -> Unit = { message -> Log.i(TAG, message) },
) {
    @Volatile private var running = false
    private var thread: Thread? = null
    private val lock = Any()

    fun start() {
        if (intervalMs <= 0L) return
        synchronized(lock) {
            if (running) return
            running = true
            thread = Thread({ runLoop() }, "obot-ble-heartbeat").apply {
                isDaemon = true
                start()
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            running = false
            thread?.interrupt()
            thread = null
        }
    }

    private fun runLoop() {
        var failures = 0
        try {
            while (running) {
                if (!isActive()) {
                    infoLogger("ble control heartbeat stopped: session inactive")
                    break
                }
                try {
                    sleeper(intervalMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                if (!running) break
                if (!isActive()) {
                    infoLogger("ble control heartbeat stopped: session inactive")
                    break
                }
                try {
                    sendPing()
                    failures = 0
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                } catch (error: Exception) {
                    failures += 1
                    if (failures == 1 || failures % 30 == 0) {
                        warnLogger("ble control heartbeat ping failed (count=$failures): ${error.message}")
                    }
                }
            }
        } finally {
            synchronized(lock) {
                if (thread === Thread.currentThread()) {
                    running = false
                    thread = null
                }
            }
        }
    }

    companion object {
        private const val TAG = "BleControlHeartbeat"
    }
}
