package com.obot.app.bridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object BleControlGatt {
    const val DEVICE_NAME_PREFIX = "obot"
    const val PREFS_NAME = "obot_ble"
    const val KEY_LAST_ADDRESS = "last_address"
    const val REPLY_TIMEOUT_MS = 8_000L
    const val CONNECT_TIMEOUT_MS = 12_000L
    const val MAX_WRITE_RETRIES = 1
    const val SCAN_TIMEOUT_MS = 10_000L
    const val MAX_RECONNECT_ATTEMPTS = 3
    const val RECONNECT_DELAY_MS = 1_000L
    const val HEARTBEAT_INTERVAL_MS = 5_000L
    const val REQUESTED_MTU = 517
    const val DEFAULT_MTU = 23
    const val ATT_HEADER_BYTES = 3

    // 必须与 src/firmware/hid_bridge/gatt_control.h 的私有服务保持一致（t033）。
    val SERVICE_UUID: UUID = UUID.fromString("a1fe0000-5a1e-4c1f-9a20-3d0b1c2e4f01")
    val WRITE_UUID: UUID = UUID.fromString("a1fe0001-5a1e-4c1f-9a20-3d0b1c2e4f01")
    val NOTIFY_UUID: UUID = UUID.fromString("a1fe0002-5a1e-4c1f-9a20-3d0b1c2e4f01")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** 只接受 `obot` 前缀后紧跟分隔符（`-`/空格）的欧宝外设名；裸前缀或拼接字母不算候选。 */
    fun isPeripheralDeviceName(name: String?): Boolean {
        val clean = name?.trim() ?: return false
        if (!clean.startsWith(DEVICE_NAME_PREFIX)) return false
        val next = clean.getOrNull(DEVICE_NAME_PREFIX.length) ?: return false
        return !next.isLetterOrDigit()
    }
}

/** 设备发现与绑定记忆：优先已配对设备，其次短时 BLE 扫描。 */
class BleDeviceDiscovery(private val context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(BleControlGatt.PREFS_NAME, Context.MODE_PRIVATE)

    @SuppressLint("MissingPermission")
    fun bondedCandidates(): List<BluetoothDevice> =
        (BluetoothAdapter.getDefaultAdapter()?.bondedDevices ?: emptySet())
            .filter { BleControlGatt.isPeripheralDeviceName(it.name) }

    private val scanHandler = Handler(Looper.getMainLooper())
    private var scanCallback: ScanCallback? = null

    @SuppressLint("MissingPermission")
    fun startScan(onFound: (BluetoothDevice) -> Unit) {
        stopScan()
        val scanner = BluetoothAdapter.getDefaultAdapter()?.bluetoothLeScanner ?: return
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                val device = result?.device ?: return
                if (device.name?.startsWith(BleControlGatt.DEVICE_NAME_PREFIX) == true) {
                    stopScan()
                    onFound(device)
                }
            }
        }
        scanCallback = callback
        scanner.startScan(callback)
        scanHandler.postDelayed({ stopScan() }, BleControlGatt.SCAN_TIMEOUT_MS)
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        scanHandler.removeCallbacksAndMessages(null)
        scanCallback?.let { BluetoothAdapter.getDefaultAdapter()?.bluetoothLeScanner?.stopScan(it) }
        scanCallback = null
    }

    fun remember(address: String) {
        prefs.edit().putString(BleControlGatt.KEY_LAST_ADDRESS, address).apply()
    }

    /** 清除已记忆的最近连接地址（解绑后避免残影回指旧板）。 */
    fun forget(address: String? = null) {
        val current = lastAddress() ?: return
        if (address.isNullOrBlank() || current.equals(address.trim(), ignoreCase = true)) {
            prefs.edit().remove(BleControlGatt.KEY_LAST_ADDRESS).apply()
        }
    }

    fun lastAddress(): String? = prefs.getString(BleControlGatt.KEY_LAST_ADDRESS, null)

    fun resolveLastDevice(): BluetoothDevice? {
        val address = lastAddress() ?: return null
        return bondedCandidates().firstOrNull { it.address == address }
    }

    /**
     * 按 MAC 解析已绑定设备：优先已配对列表，其次 `getRemoteDevice`（配对完成瞬间列表可能尚未刷新），
     * 非绑定态一律不返回，避免把目标板解析成另一块板。
     */
    @SuppressLint("MissingPermission")
    fun resolveDevice(address: String): BluetoothDevice? = runCatching {
        val normalized = address.trim()
        if (normalized.isEmpty()) return@runCatching null
        bondedCandidates().firstOrNull { it.address.equals(normalized, ignoreCase = true) }?.let {
            return@runCatching it
        }
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return@runCatching null
        adapter.getRemoteDevice(normalized).takeIf { it.bondState == BluetoothDevice.BOND_BONDED }
    }.getOrNull()
}

/** GATT 控制特征同时承载写入与回复通知，断连回调驱动复位重连。 */
@SuppressLint("MissingPermission")
class BleGattTransport(
    private val context: Context,
) : HidTransport {
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var connectedDevice: PeripheralIdentity? = null
    @Volatile private var writeCharacteristic: BluetoothGattCharacteristic? = null
    @Volatile var lastRssiDbm: Int? = null
        private set
    @Volatile private var voiceControlCharacteristic: BluetoothGattCharacteristic? = null
    @Volatile private var otaDataCharacteristic: BluetoothGattCharacteristic? = null
    @Volatile private var otaNotifyCharacteristic: BluetoothGattCharacteristic? = null
    @Volatile private var mtu = BleControlGatt.DEFAULT_MTU
    @Volatile private var writeStatus = BluetoothGatt.GATT_FAILURE
    @Volatile var lastConnectFailure: BleGattConnectFailure? = null
        private set
    @Volatile private var connectPhase = BleGattConnectPhase.IDLE
    @Volatile private var callbackFailure: BleGattConnectFailure? = null
    private val commandLock = Any()
    private val emergencyLock = Any()
    private val attWriteLock = Any()
    private val commandEpoch = AtomicInteger()
    @Volatile private var commandReply: ReplySlot? = null
    @Volatile private var emergencyReply: ReplySlot? = null
    private val otaNotifyQueue = LinkedBlockingQueue<String>(32)
    private val connected = AtomicBoolean(false)
    private val serviceDiscoveryStarted = AtomicBoolean(false)
    private val serviceCacheRefreshed = AtomicBoolean(false)
    @Volatile private var writeAck = CountDownLatch(1)
    @Volatile private var ready = CountDownLatch(1)

    var onDisconnected: (() -> Unit)? = null
    var onAudioPacket: ((ByteArray) -> Unit)? = null
    var onStatusJson: ((String) -> Unit)? = null
    var onControlEvent: ((PeripheralControlEvent) -> Unit)? = null
    var onRssiRead: ((Int) -> Unit)? = null
    var smpSettleDelayProvider: () -> Long = { 0L }
    private val mainHandler = Handler(Looper.getMainLooper())

    private class ReplySlot(request: String) {
        val requestId = request.substringBefore(' ').toIntOrNull()
        val lines = LinkedBlockingQueue<String>(1)
    }

    private fun offerReply(line: String) {
        if (line.startsWith("status ")) {
            onStatusJson?.invoke(line.removePrefix("status ").trim())
            return
        }
        if (line.startsWith("warn ")) return
        val id = line.substringBefore(' ').toIntOrNull()
        val urgent = emergencyReply
        val normal = commandReply
        when {
            urgent != null && id != null && urgent.requestId == id -> urgent.lines.offer(line)
            normal != null && (id == null || normal.requestId == id) -> normal.lines.offer(line)
            urgent != null && id == null -> urgent.lines.offer(line)
        }
    }

    private fun interruptWaiters() {
        commandEpoch.incrementAndGet()
        commandReply?.lines?.offer("")
        emergencyReply?.lines?.offer("")
        otaNotifyQueue.offer("")
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
            if (gatt == null || gatt !== this@BleGattTransport.gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                connectPhase = BleGattConnectPhase.WAITING_MTU
                val delayMs = smpSettleDelayProvider().coerceAtLeast(0L)
                if (delayMs == 0L) {
                    if (!gatt.requestMtu(BleControlGatt.REQUESTED_MTU)) {
                        callbackFailure = BleGattConnectFailure.MTU_FAILED
                        ready.countDown()
                    }
                } else {
                    mainHandler.postDelayed({
                        if (gatt === this@BleGattTransport.gatt && !gatt.requestMtu(BleControlGatt.REQUESTED_MTU)) {
                            callbackFailure = BleGattConnectFailure.MTU_FAILED
                            ready.countDown()
                        }
                    }, delayMs)
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val wasConnected = connected.getAndSet(false)
                // 连接建立前断开记 DISCONNECTED；进入 MTU/服务发现/描述符阶段后的断开
                // 保留当前阶段归因，避免把 MTU 无响应后的系统断链误报为普通断链。
                if (connectPhase == BleGattConnectPhase.WAITING_CONNECT) {
                    callbackFailure = BleGattConnectFailure.DISCONNECTED
                }
                lastRssiDbm = null
                interruptWaiters()
                writeStatus = BluetoothGatt.GATT_FAILURE
                writeAck.countDown()
                ready.countDown()
                if (wasConnected) onDisconnected?.invoke()
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (gatt !== this@BleGattTransport.gatt) return
            // An existing Android ACL can report its negotiated MTU more than once.
            if (!serviceDiscoveryStarted.compareAndSet(false, true)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                callbackFailure = BleGattConnectFailure.MTU_FAILED
                ready.countDown()
                return
            }
            this@BleGattTransport.mtu = mtu
            connectPhase = BleGattConnectPhase.WAITING_SERVICES
            if (!gatt.discoverServices()) {
                callbackFailure = BleGattConnectFailure.SERVICE_DISCOVERY_FAILED
                ready.countDown()
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
            if (gatt == null || gatt !== this@BleGattTransport.gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                callbackFailure = BleGattConnectFailure.SERVICE_DISCOVERY_FAILED
                ready.countDown()
                return
            }
            if (gatt.getService(BleOtaGatt.SERVICE_UUID) == null &&
                serviceCacheRefreshed.compareAndSet(false, true) &&
                refreshGattCache(gatt) &&
                gatt.discoverServices()
            ) {
                android.util.Log.i("BleGattTransport", "Refreshed GATT cache for OTA service discovery")
                return
            }
            val characteristic = gatt.getService(BleControlGatt.SERVICE_UUID)
                ?.getCharacteristic(BleControlGatt.WRITE_UUID)
            val descriptor = characteristic?.getDescriptor(BleControlGatt.CCCD_UUID)
            connectPhase = BleGattConnectPhase.WAITING_DESCRIPTOR
            if (descriptor == null || !gatt.setCharacteristicNotification(characteristic, true)) {
                callbackFailure = BleGattConnectFailure.GATT_SETUP_FAILED
                ready.countDown()
                return
            }
            val started = BleVoiceGatt.writeDescriptorCompat(
                gatt, descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            )
            if (!started) {
                callbackFailure = BleGattConnectFailure.GATT_SETUP_FAILED
                ready.countDown()
            }
        }

        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
            if (gatt !== this@BleGattTransport.gatt || status != BluetoothGatt.GATT_SUCCESS) return
            lastRssiDbm = rssi
            onRssiRead?.invoke(rssi)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (gatt !== this@BleGattTransport.gatt || descriptor.uuid != BleControlGatt.CCCD_UUID) return
            when (descriptor.characteristic.uuid) {
                BleControlGatt.WRITE_UUID -> {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        callbackFailure = BleGattConnectFailure.GATT_SETUP_FAILED
                        ready.countDown()
                        return
                    }
                    writeCharacteristic = descriptor.characteristic
                    if (!subscribeStatusIfPresent(gatt) && !subscribeVoiceIfPresent(gatt) && !subscribeOtaIfPresent(gatt)) {
                        markReady()
                    }
                }
                BleControlGatt.NOTIFY_UUID -> {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        android.util.Log.w("BleGattTransport", "status notify CCCD write failed status=$status")
                    }
                    if (!subscribeVoiceIfPresent(gatt) && !subscribeOtaIfPresent(gatt)) {
                        markReady()
                    }
                }
                BleVoiceGatt.AUDIO_UUID -> {
                    if (!subscribeOtaIfPresent(gatt)) {
                        markReady()
                    }
                }
                BleOtaGatt.NOTIFY_UUID -> {
                    android.util.Log.i("BleGattTransport", "OTA notify CCCD write status=$status")
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        val otaSvc = gatt.getService(BleOtaGatt.SERVICE_UUID)
                        otaDataCharacteristic = otaSvc?.getCharacteristic(BleOtaGatt.DATA_UUID)
                        otaNotifyCharacteristic = descriptor.characteristic
                    } else {
                        otaDataCharacteristic = null
                        otaNotifyCharacteristic = null
                    }
                    markReady()
                }
            }
        }

        private fun markReady() {
            connectPhase = BleGattConnectPhase.READY
            connected.set(true)
            ready.countDown()
        }

        private fun subscribeStatusIfPresent(gatt: BluetoothGatt): Boolean {
            val statusChar = gatt.getService(BleControlGatt.SERVICE_UUID)
                ?.getCharacteristic(BleControlGatt.NOTIFY_UUID) ?: return false
            val cccd = statusChar.getDescriptor(BleControlGatt.CCCD_UUID) ?: return false
            if (!gatt.setCharacteristicNotification(statusChar, true)) return false
            return BleVoiceGatt.writeDescriptorCompat(
                gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            )
        }

        private fun subscribeVoiceIfPresent(gatt: BluetoothGatt): Boolean {
            val voiceSvc = gatt.getService(BleVoiceGatt.SERVICE_UUID) ?: return false
            voiceControlCharacteristic = voiceSvc.getCharacteristic(BleVoiceGatt.CONTROL_UUID)
            val audioChar = voiceSvc.getCharacteristic(BleVoiceGatt.AUDIO_UUID) ?: return false
            val cccd = audioChar.getDescriptor(BleControlGatt.CCCD_UUID) ?: return false
            if (!gatt.setCharacteristicNotification(audioChar, true)) return false
            return BleVoiceGatt.writeDescriptorCompat(
                gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            )
        }

        private fun subscribeOtaIfPresent(gatt: BluetoothGatt): Boolean {
            otaDataCharacteristic = null
            otaNotifyCharacteristic = null
            val otaSvc = gatt.getService(BleOtaGatt.SERVICE_UUID) ?: run {
                android.util.Log.w("BleGattTransport", "OTA service unavailable services=${gatt.services.map { it.uuid }}")
                return false
            }
            otaSvc.getCharacteristic(BleOtaGatt.DATA_UUID) ?: run {
                android.util.Log.w("BleGattTransport", "OTA DATA_UUID missing")
                return false
            }
            val notifyChar = otaSvc.getCharacteristic(BleOtaGatt.NOTIFY_UUID) ?: run {
                android.util.Log.w("BleGattTransport", "OTA NOTIFY_UUID missing")
                return false
            }
            val cccd = notifyChar.getDescriptor(BleControlGatt.CCCD_UUID) ?: run {
                android.util.Log.w("BleGattTransport", "OTA NOTIFY CCCD missing")
                return false
            }
            if (!gatt.setCharacteristicNotification(notifyChar, true)) {
                android.util.Log.w("BleGattTransport", "setCharacteristicNotification failed for OTA NOTIFY")
                return false
            }
            val started = BleVoiceGatt.writeDescriptorCompat(
                gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            )
            if (!started) android.util.Log.w("BleGattTransport", "writeDescriptorCompat failed for OTA NOTIFY")
            return started
        }

        private fun refreshGattCache(gatt: BluetoothGatt): Boolean = runCatching {
            (gatt.javaClass.getMethod("refresh").invoke(gatt) as? Boolean) == true
        }.getOrDefault(false)

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt?,
            characteristic: BluetoothGattCharacteristic?,
            status: Int,
        ) {
            val uuid = characteristic?.uuid
            if (gatt == null || gatt !== this@BleGattTransport.gatt ||
                (uuid != BleControlGatt.WRITE_UUID &&
                    uuid != BleVoiceGatt.CONTROL_UUID &&
                    uuid != BleOtaGatt.DATA_UUID)
            ) return
            writeStatus = status
            writeAck.countDown()
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (Build.VERSION.SDK_INT >= 33 || gatt !== this@BleGattTransport.gatt) return
            when (characteristic.uuid) {
                BleControlGatt.WRITE_UUID -> characteristic.value?.let { offerReply(String(it, StandardCharsets.UTF_8).trim()) }
                BleControlGatt.NOTIFY_UUID -> characteristic.value?.let { dispatchStatusOrEvent(String(it, StandardCharsets.UTF_8).trim()) }
                BleVoiceGatt.AUDIO_UUID -> characteristic.value?.let { onAudioPacket?.invoke(it) }
                BleOtaGatt.NOTIFY_UUID -> characteristic.value?.let { otaNotifyQueue.offer(String(it, StandardCharsets.UTF_8).trim()) }
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (gatt !== this@BleGattTransport.gatt) return
            when (characteristic.uuid) {
                BleControlGatt.WRITE_UUID -> offerReply(String(value, StandardCharsets.UTF_8).trim())
                BleControlGatt.NOTIFY_UUID -> dispatchStatusOrEvent(String(value, StandardCharsets.UTF_8).trim())
                BleVoiceGatt.AUDIO_UUID -> onAudioPacket?.invoke(value)
                BleOtaGatt.NOTIFY_UUID -> otaNotifyQueue.offer(String(value, StandardCharsets.UTF_8).trim())
            }
        }
    }

    private fun dispatchStatusOrEvent(raw: String) {
        dispatchPayload(
            raw = raw,
            onStatus = { onStatusJson?.invoke(it) },
            onEvent = { onControlEvent?.invoke(it) },
        )
    }

    fun connect(device: BluetoothDevice, timeoutMs: Long = BleControlGatt.CONNECT_TIMEOUT_MS): Boolean {
        close()
        otaNotifyQueue.clear()
        ready = CountDownLatch(1)
        serviceDiscoveryStarted.set(false)
        serviceCacheRefreshed.set(false)
        lastConnectFailure = null
        callbackFailure = null
        connectPhase = BleGattConnectPhase.WAITING_CONNECT
        connectedDevice = PeripheralIdentity(address = device.address, name = device.name)
        gatt = device.connectGatt(context, false, callback)
        val ok = try {
            gatt != null && ready.await(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS) && connected.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (ok) {
            connectPhase = BleGattConnectPhase.READY
            lastConnectFailure = null
            return true
        }
        lastConnectFailure = if (gatt == null) {
            BleGattConnectFailure.CONNECT_FAILED
        } else {
            callbackFailure ?: classifyGattConnectTimeout(connectPhase)
        }
        close()
        return false
    }

    override fun peripheralIdentity(): PeripheralIdentity? = connectedDevice

    override fun write(line: String): String = writeCurrent(line) { true }

    override fun writeCurrent(line: String, isCurrent: () -> Boolean): String {
        val epoch = commandEpoch.get()
        return synchronized(commandLock) {
            if (emergencyReply != null) throw HidLinkException("停止进行中，拒绝指令")
            val slot = ReplySlot(line)
            commandReply = slot
            try {
                exchange(line, slot, epoch, isCurrent)
            } finally {
                commandReply = null
            }
        }
    }

    override fun writeEmergency(line: String): String = synchronized(emergencyLock) {
        val slot = ReplySlot(line)
        emergencyReply = slot
        val epoch = commandEpoch.incrementAndGet()
        try {
            exchange(line, slot, epoch) { true }
        } finally {
            emergencyReply = null
        }
    }

    private fun exchange(
        line: String,
        slot: ReplySlot,
        epoch: Int,
        isCurrent: () -> Boolean,
    ): String {
        val connection = gatt ?: throw HidLinkException("GATT 链路未连接")
        val characteristic = writeCharacteristic
            ?: throw HidLinkException("GATT 写入特征不可用")
        val value = line.toByteArray(StandardCharsets.UTF_8)
        val maxBytes = minOf(mtu - BleControlGatt.ATT_HEADER_BYTES, HidProtocol.MAX_REQUEST_BYTES)
        if (value.size > maxBytes) throw HidLinkException("GATT 帧超过链路可用的 $maxBytes 字节")
        repeat(BleControlGatt.MAX_WRITE_RETRIES + 1) {
            writeFrame(connection, characteristic, value, epoch, isCurrent)
            val reply = slot.lines.poll(BleControlGatt.REPLY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (reply != null) {
                if (reply.isEmpty()) throw HidLinkException("GATT 链路已断开")
                return reply
            }
        }
        throw HidLinkException("GATT 回复超时")
    }

    private fun writeFrame(
        connection: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        epoch: Int,
        isCurrent: () -> Boolean,
    ) = synchronized(attWriteLock) {
        // Android allows one ATT operation at a time. Release this lock after
        // the ATT acknowledgement so emergency reset can precede a gesture reply.
        if (epoch != commandEpoch.get() || !isCurrent()) {
            throw HidLinkException("指令已由停止或断连取消")
        }
        if (!connected.get() || connection !== gatt) throw HidLinkException("GATT 链路已断开")
        writeStatus = BluetoothGatt.GATT_FAILURE
        writeAck = CountDownLatch(1)
        val started = BleVoiceGatt.writeCharacteristicCompat(connection, characteristic, value)
        if (!started) throw HidLinkException("GATT 写入未启动")
        if (!writeAck.await(BleControlGatt.REPLY_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw HidLinkException("GATT 写入超时")
        }
        if (writeStatus != BluetoothGatt.GATT_SUCCESS) {
            throw HidLinkException("GATT 写入失败（状态 $writeStatus）")
        }
    }

    /** 向外设语音控制特征写入单字节指令：'m' 静音、'u' 解除静音、'l' 开启免唤醒续听。 */
    internal fun hasVoiceControl(): Boolean = voiceControlCharacteristic != null

    fun writeVoiceControl(cmd: Byte): Boolean = synchronized(attWriteLock) {
        val connection = gatt ?: return false
        val chr = voiceControlCharacteristic ?: return false
        if (!connected.get()) return false
        writeStatus = BluetoothGatt.GATT_FAILURE
        writeAck = CountDownLatch(1)
        val started = BleVoiceGatt.writeCharacteristicCompat(connection, chr, byteArrayOf(cmd))
        if (!started) {
            android.util.Log.w("BleGattTransport", "writeVoiceControl start failed cmd=$cmd props=${chr.properties}")
            return false
        }
        val ok = try {
            writeAck.await(BleControlGatt.REPLY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!ok || writeStatus != BluetoothGatt.GATT_SUCCESS) {
            android.util.Log.w("BleGattTransport", "writeVoiceControl cmd=$cmd ok=$ok status=$writeStatus")
        }
        ok && writeStatus == BluetoothGatt.GATT_SUCCESS
    }

    internal fun hasOtaService(): Boolean =
        otaDataCharacteristic != null && otaNotifyCharacteristic != null

    internal fun otaMaxPayloadBytes(): Int =
        (mtu - BleControlGatt.ATT_HEADER_BYTES - BleOtaGatt.PACKET_HEADER_BYTES)
            .coerceAtMost(BleOtaGatt.MAX_CHUNK_PAYLOAD)

    internal fun drainOtaNotifications() {
        otaNotifyQueue.clear()
    }

    internal fun pollOtaNotify(timeoutMs: Long): String {
        if (!connected.get()) throw HidLinkException("GATT 链路已断开")
        val msg = otaNotifyQueue.poll(timeoutMs, TimeUnit.MILLISECONDS)
        if (msg == null) {
            if (!connected.get()) throw HidLinkException("GATT 链路已断开")
            throw HidLinkException("OTA 确认超时")
        }
        if (msg.isEmpty() || !connected.get()) throw HidLinkException("GATT 链路已断开")
        return msg
    }

    internal fun writeOtaChunk(packet: ByteArray, withResponse: Boolean) = synchronized(attWriteLock) {
        val connection = gatt ?: throw HidLinkException("GATT 链路未连接")
        val chr = otaDataCharacteristic ?: throw HidLinkException("外设固件不支持 BLE OTA 服务")
        if (!connected.get() || connection !== gatt) throw HidLinkException("GATT 链路已断开")
        val maxBytes = mtu - BleControlGatt.ATT_HEADER_BYTES
        if (packet.size > maxBytes) throw HidLinkException("OTA 分块超过链路 MTU ($maxBytes 字节)")
        writeStatus = BluetoothGatt.GATT_FAILURE
        writeAck = CountDownLatch(1)
        val writeType = if (withResponse) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        val started = BleVoiceGatt.writeCharacteristicCompat(connection, chr, packet, writeType)
        if (!started) throw HidLinkException("OTA 分块写入未启动")
        if (!writeAck.await(BleControlGatt.REPLY_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw HidLinkException("OTA 分块写入超时")
        }
        if (writeStatus != BluetoothGatt.GATT_SUCCESS) {
            throw HidLinkException("OTA 分块写入失败（状态 $writeStatus）")
        }
    }

    override fun state(): LinkState =
        if (connected.get() && writeCharacteristic != null) LinkState.CONNECTED else LinkState.DISCONNECTED

    /** 主动读取当前已连 BLE 外设的信号强度；结果经 [onRssiRead] 回调。 */
    fun readRemoteRssi(): Boolean {
        val current = gatt ?: return false
        if (!connected.get()) return false
        return runCatching { current.readRemoteRssi() }.getOrDefault(false)
    }

    internal companion object {
        /** STATUS 特征上同时承载周期状态 JSON 与 BOOT 事件；按 event 键分发。 */
        internal fun dispatchPayload(
            raw: String,
            onStatus: (String) -> Unit,
            onEvent: (PeripheralControlEvent) -> Unit,
        ) {
            val event = HidProtocol.parseControlEvent(raw)
            if (event != null) onEvent(event) else onStatus(raw)
        }
    }

    override fun close() {
        mainHandler.removeCallbacksAndMessages(null)
        connected.set(false)
        val current = gatt
        gatt = null
        lastRssiDbm = null
        connectedDevice = null
        writeCharacteristic = null
        voiceControlCharacteristic = null
        otaDataCharacteristic = null
        otaNotifyCharacteristic = null
        mtu = BleControlGatt.DEFAULT_MTU
        connectPhase = BleGattConnectPhase.IDLE
        ready.countDown()
        writeStatus = BluetoothGatt.GATT_FAILURE
        writeAck.countDown()
        interruptWaiters()
        current?.close()
    }
}
