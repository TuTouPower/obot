package com.obot.app.bridge

import android.bluetooth.BluetoothDevice
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 装配 GATT 传输、设备记忆与协议客户端：断连回调必须落到客户端，
 * 否则空闲态断连后重连不会触发 reset 释放（AC-001）。
 */
class BleBridgeSession internal constructor(
    private val transport: BleGattTransport,
    private val discovery: BleDeviceDiscovery,
    private val reconnectDelayMs: Long,
    private val resolveReconnectDevice: () -> BluetoothDevice?,
    private val connectTransport: (BluetoothDevice) -> Boolean,
    private val beforeReconnectAttempt: (BluetoothDevice) -> Unit = {},
    private val onStateChanged: (String) -> Unit = {},
    heartbeatIntervalMs: Long = 0L,
    private val reconnectDelayForAttempt: (Int) -> Long = { reconnectDelayMs },
    private val reconnectSleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val onConnectFailure: (BleGattConnectFailure?) -> String? = { null },
    private val onConnectSuccess: () -> Unit = {},
    private val onReconnectAttemptFailed: (String) -> Unit = {},
) {
    constructor(
        transport: BleGattTransport,
        discovery: BleDeviceDiscovery,
        onStateChanged: (String) -> Unit = {},
    ) : this(
        transport = transport,
        discovery = discovery,
        reconnectDelayMs = BleControlGatt.RECONNECT_DELAY_MS,
        resolveReconnectDevice = { discovery.resolveLastDevice() },
        connectTransport = { transport.connect(it) },
        onStateChanged = onStateChanged,
    )
    val client: BleHidClient = BleHidClient(transport)
    private val stateLock = Any()
    private val reconnecting = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    @Volatile var autoReconnectEnabled: Boolean = true
    @Volatile var lastConnectError: String? = null
        private set
    @Volatile
    private var reconnectThread: Thread? = null
    private val heartbeat = BleControlHeartbeat(
        intervalMs = heartbeatIntervalMs,
        isActive = { !closed.get() && client.connected },
        sendPing = { if (!closed.get() && client.connected) client.send("ping") },
    )

    init {
        transport.onDisconnected = {
            if (!closed.get()) {
                heartbeat.stop()
                client.onDisconnected()
                onStateChanged("disconnected")
                if (autoReconnectEnabled) autoReconnect()
            }
        }
    }

    fun connect(): Boolean {
        if (closed.get()) return false
        val device = discovery.resolveLastDevice() ?: discovery.bondedCandidates().firstOrNull()
            ?: return recordConnectFailure(null)
        return connect(device)
    }

    fun connect(device: BluetoothDevice): Boolean {
        if (closed.get()) return false
        lastConnectError = null
        if (!connectTransport(device)) {
            recordConnectFailure(transport.lastConnectFailure)
            onStateChanged("connect_failed")
            return false
        }
        discovery.remember(device.address)
        client.connect()
        onConnectSuccess()
        heartbeat.start()
        onStateChanged("connected")
        return true
    }

    private fun recordConnectFailure(failure: BleGattConnectFailure?): Boolean {
        synchronized(stateLock) {
            if (!closed.get()) lastConnectError = onConnectFailure(failure)
        }
        return false
    }

    /** 自动重连失败写回：与 close() 共用 stateLock，关闭先行时丢弃全部计数与回调。 */
    private fun recordReconnectFailure(
        failure: BleGattConnectFailure?,
        diagnoseFromAssigned: Boolean,
    ): String? = synchronized(stateLock) {
        if (closed.get()) {
            null
        } else {
            val assigned = onConnectFailure(failure)
            lastConnectError = assigned
            peripheralConnectErrorMessage(
                targetAddress = null,
                diagnosed = if (diagnoseFromAssigned) assigned else null,
            ).also(onReconnectAttemptFailed)
        }
    }

    /** 显式关闭会话并终止后台重连线程，防止旧会话重连后污染新会话状态。 */
    fun close() {
        synchronized(stateLock) {
            if (!closed.compareAndSet(false, true)) return
        }
        heartbeat.stop()
        transport.onDisconnected = {}
        reconnectThread?.interrupt()
        reconnectThread = null
        runCatching { client.close() }
    }

    private fun autoReconnect() {
        if (!autoReconnectEnabled || closed.get() || !reconnecting.compareAndSet(false, true)) return
        val thread = Thread {
            try {
                repeat(BleControlGatt.MAX_RECONNECT_ATTEMPTS) { attempt ->
                    if (closed.get()) return@Thread
                    try {
                        reconnectSleeper(reconnectDelayForAttempt(attempt).coerceAtLeast(0L))
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    if (closed.get()) return@Thread
                    val device = resolveReconnectDevice() ?: return@repeat
                    runCatching { beforeReconnectAttempt(device) }
                    val reconnected = try {
                        if (!connectTransport(device)) {
                            val failureMessage = recordReconnectFailure(
                                failure = transport.lastConnectFailure,
                                diagnoseFromAssigned = true,
                            )
                            if (failureMessage == null) return@Thread
                            false
                        } else if (closed.get()) {
                            runCatching { transport.close() }
                            return@Thread
                        } else {
                            discovery.remember(device.address)
                            client.connect()
                            val completed = synchronized(stateLock) {
                                if (closed.get()) {
                                    false
                                } else {
                                    onConnectSuccess()
                                    lastConnectError = null
                                    heartbeat.start()
                                    true
                                }
                            }
                            if (!completed) {
                                runCatching { transport.close() }
                                return@Thread
                            }
                            true
                        }
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        runCatching { client.close() }
                        return@Thread
                    } catch (_: Exception) {
                        val failureMessage = recordReconnectFailure(
                            failure = null,
                            diagnoseFromAssigned = false,
                        )
                        runCatching { transport.close() }
                        if (failureMessage == null) return@Thread
                        false
                    }
                    if (reconnected) {
                        // 状态回调会进入宿主 handleLinkTransition 再取宿主 lock，
                        // 不得在持有 stateLock 时调用，否则与宿主持 lock 调 close() 形成 AB-BA 死锁。
                        val shouldNotify = synchronized(stateLock) { !closed.get() }
                        if (shouldNotify) onStateChanged("reconnected")
                        return@Thread
                    }
                    if (closed.get()) return@Thread
                }
                val shouldNotifyFailed = synchronized(stateLock) { !closed.get() }
                if (shouldNotifyFailed) onStateChanged("reconnect_failed")
            } finally {
                reconnecting.set(false)
            }
        }.apply { isDaemon = true }
        reconnectThread = thread
        thread.start()
    }
}
