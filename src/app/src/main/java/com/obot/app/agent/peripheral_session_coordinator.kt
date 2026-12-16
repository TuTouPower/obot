package com.obot.app.agent

// 双模外设会话协调器（t0198 自 StandaloneAgentHost 拆出）：USB 插拔监听与有线接管、
// 蓝牙开关/ACL 唤醒监听、断链恢复与 BLE 回退编排。会话安装核心（控制栈安装、
// 指针/文本路由）仍由宿主持有，经回调在同一把锁内调用。
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.obot.app.bridge.AndroidWiredEndpointSource
import com.obot.app.bridge.BleDeviceDiscovery
import com.obot.app.bridge.BleHidClient
import com.obot.app.bridge.ControlTransport
import com.obot.app.bridge.PeripheralIdentity
import com.obot.app.bridge.UsbCdcDeviceFilter
import com.obot.app.bridge.UsbCdcTransport
import com.obot.app.bridge.UsbPeripheralKey
import com.obot.app.bridge.UsbSerialEndpoint
import com.obot.app.bridge.WiredEndpointSource
import com.obot.app.service.AutoRecoveryPreferences
import com.obot.app.service.BluetoothPeripheralWatcher
import com.obot.app.ui.MainActivity
import com.obot.app.service.UsbPeripheralWatcher
import java.util.concurrent.TimeUnit

/** Wired control link: native USB CDC transport plus its numbered-command client. */
internal class WiredSession(
    val transport: UsbCdcTransport,
    val client: BleHidClient,
    val deviceKey: UsbPeripheralKey? = null,
)

internal class PeripheralSessionCoordinator(
    private val lock: Any,
    private val reconnectExecutor: java.util.concurrent.ScheduledExecutorService,
    private val updatePeripheral: ((PeripheralStatusSnapshot) -> PeripheralStatusSnapshot) -> Unit,
    private val peripheralSnapshot: () -> PeripheralStatusSnapshot,
    private val installControlStack: (Context, BleHidClient, PeripheralIdentity?, ControlTransport) -> PeripheralStatusSnapshot,
    private val closeSession: () -> Unit,
    private val cancelBackgroundReconnect: () -> Unit,
    private val connectBle: (Context) -> PeripheralStatusSnapshot,
    private val hasBleSession: () -> Boolean,
    private val clearPointerStack: () -> Unit,
    private val ensureInitialized: () -> Unit,
    private val refreshBundledFirmware: (Context) -> Unit,
    private val bleRestoreOverrideProvider: () -> ((Context) -> Unit)?,
    private val appContextProvider: () -> Context?,
    private val setAppContext: (Context?) -> Unit,
    private val applyKeepAwake: (Context) -> Unit,
    private val connectInFlightCount: () -> Int,
    private val hasClientOverride: () -> Boolean,
    private val activeClientConnected: () -> Boolean,
    private val otaRunning: java.util.concurrent.atomic.AtomicBoolean,
    private val reconnectDelayForAttempt: (Int) -> Long = { BleAutoReconnectBackoff.delayForAttempt(it) },
    private val initialReconnectDelayMs: () -> Long = { 0L },
) {
    @Volatile
    internal var wiredSession: WiredSession? = null

    /** 进程内 USB 手动断开标记：防 Activity 重建 ensureUsbWatcher 对账立即重连，物理插拔到达即复位。 */
    @Volatile
    internal var usbManuallyDisconnected: Boolean = false

    @Volatile
    internal var wiredEndpointSource: WiredEndpointSource? = null

    @Volatile
    internal var usbWatcher: UsbPeripheralWatcher? = null

    @Volatile
    internal var bluetoothWatcher: BluetoothPeripheralWatcher? = null

    @Volatile
    internal var autoReconnectConnector: ((Context) -> PeripheralStatusSnapshot)? = null

    @Volatile
    internal var autoReconnectScheduler: ((Long, () -> Unit) -> () -> Unit)? = null

    @Volatile
    internal var bondedPeripheralChecker: ((Context) -> Boolean)? = null

    private val autoReconnectInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private var reconnectGeneration = 0L
    private var pendingReconnectCancel: (() -> Unit)? = null

    private companion object {
        const val TAG = "ObotStandalone"
    }

    /**
     * 监听原生 USB 插拔：授权 CDC 复合设备即接管为有线控制链路，拔线清理并回退 BLE。
     *
     * 有线链路不需要蓝牙权限或配对；USB 权限仅在未授权时申请一次。
     * 注册接收器后立即做一次已插入设备对账：进程冷启动、无障碍服务重绑或
     * Activity 由 `USB_DEVICE_ATTACHED` 拉起时，广播早已派发完毕，只能靠这次对账接管，
     * 否则固件静默 BLE 广播期间会没有任何可用控制通道。
     */
    fun ensureUsbWatcher(context: Context) {
        val appContext = context.applicationContext
        setAppContext(appContext)
        applyKeepAwake(appContext)
        synchronized(lock) {
            if (usbWatcher == null) {
                val watcher = UsbPeripheralWatcher(
                    context = appContext,
                    onDeviceAttached = { key -> scheduleWiredReconcile(attached = true, deviceKey = key) },
                    onDeviceDetached = { key -> scheduleWiredReconcile(attached = false, deviceKey = key) },
                )
                watcher.start()
                usbWatcher = watcher
            }
        }
        scheduleWiredReconcile(attached = true, deviceKey = null)
    }

    /**
     * 监听系统蓝牙总开关恢复（`STATE_ON`）与已绑定外设底层 ACL 建链（`ACTION_ACL_CONNECTED`）：
     * 覆盖蓝牙开关切换及 12 次指数退避耗尽后的重新上电免交互自唤醒；回调统一切入后台执行器，
     * 避免在主线程广播派发期争抢外设会话锁或 Keystore I/O。
     */
    fun ensureBluetoothWatcher(context: Context) {
        val appContext = context.applicationContext
        setAppContext(appContext)
        synchronized(lock) {
            if (bluetoothWatcher == null) {
                val watcher = BluetoothPeripheralWatcher(
                    context = appContext,
                    onAdapterOn = {
                        scheduleBluetoothReconnect(appContext, "bluetooth_state_on")
                    },
                    onBondedPeripheralAclConnected = { address ->
                        scheduleBluetoothReconnect(appContext, "bluetooth_acl_connected:$address")
                    },
                )
                watcher.start()
                bluetoothWatcher = watcher
            }
        }
    }

    private fun scheduleWiredReconcile(attached: Boolean, deviceKey: UsbPeripheralKey?) {
        val appContext = appContextProvider() ?: return
        reconnectExecutor.execute {
            runCatching {
                if (attached) handleUsbAttached(appContext, deviceKey) else handleUsbDetached(appContext, deviceKey)
            }.onFailure { Log.w(TAG, "USB 热切处理失败: ${it.message}") }
        }
    }

    internal fun handleUsbAttached(context: Context, deviceKey: UsbPeripheralKey?) {
        // Attach filtering stays in the discovery layer; an unknown vendor is
        // refused here so unrelated plugs never prompt for USB permission.
        if (deviceKey != null && deviceKey.vendorId != UsbCdcDeviceFilter.ESPRESSIF_VENDOR_ID) return
        if (deviceKey != null) {
            usbManuallyDisconnected = false
        } else if (usbManuallyDisconnected) {
            return
        }
        val active = synchronized(lock) { wiredSession }
        if (active != null && active.client.connected) return
        // A wired session whose auth layer died cannot recover in place: drop it
        // so a fresh CDC handshake can be opened on the endpoint below.
        val hadDeadWired = active != null
        if (hadDeadWired) synchronized(lock) { closeWiredLocked() }
        val source = wiredEndpointSource
            ?: AndroidWiredEndpointSource().also { wiredEndpointSource = it }
        val endpoint = runCatching {
            source.acquire(context.applicationContext, requestPermission = true)
        }.getOrNull()
        if (endpoint == null) {
            if (hadDeadWired) restoreBleAfterWired(context)
            return
        }
        attachWiredControl(
            context = context,
            endpoint = endpoint.endpoint,
            deviceKey = deviceKey ?: endpoint.deviceKey,
        )
    }

    /**
     * 拔线：只有当前有线会话所依赖的设备真正离开时才断开。
     *
     * 系统未提供 `EXTRA_DEVICE`（null）或拔出的是鼠标/存储盘等其他设备时保持
     * 会话不动——真实广播总是携带设备，未知来源不足以否定一条健康链路。
     */
    internal fun handleUsbDetached(context: Context, deviceKey: UsbPeripheralKey?): PeripheralStatusSnapshot {
        if (deviceKey == null) return peripheralSnapshot()
        if (deviceKey.vendorId == UsbCdcDeviceFilter.ESPRESSIF_VENDOR_ID) usbManuallyDisconnected = false
        val active = synchronized(lock) { wiredSession } ?: return peripheralSnapshot()
        val activeKey = active.deviceKey ?: return peripheralSnapshot()
        if (activeKey.deviceId != deviceKey.deviceId) return peripheralSnapshot()
        return detachWiredControl(context)
    }

    /**
     * 有线接管：先关闭 BLE 会话释放其输入，再建立 CDC 会话并优先走 `usb_abs`。
     * 握手失败时恢复原 BLE 连接，绝不并发双写。
     */
    internal fun attachWiredControl(
        context: Context,
        endpoint: UsbSerialEndpoint,
        deviceKey: UsbPeripheralKey? = null,
    ): PeripheralStatusSnapshot {
        val appContext = context.applicationContext
        usbManuallyDisconnected = false
        setAppContext(appContext)
        ensureInitialized()
        refreshBundledFirmware(appContext)
        var restoreBle = false
        synchronized(lock) {
            closeWiredLocked()
            val hadBle = hasBleSession()
            cancelBackgroundReconnect()
            closeSession()
            val newTransport = UsbCdcTransport(endpoint)
            val client = BleHidClient(
                transport = newTransport,
                onSessionLost = { handleWiredSessionLost(newTransport) },
            )
            val connected = try {
                if (!newTransport.connect()) {
                    false
                } else {
                    client.connect()
                    true
                }
            } catch (error: Exception) {
                Log.w(TAG, "有线控制握手失败: ${error.message}")
                false
            }
            if (!connected) {
                runCatching { client.close() }
                restoreBle = hadBle
                updatePeripheral {
                    disconnectedPeripheralSnapshot(it, "usb").copy(
                        linkSummary = "USB 控制通道未建立",
                        lastError = "USB 有线鉴权失败：请确认外设已刷新版固件",
                    )
                }
            } else {
                wiredSession = WiredSession(newTransport, client, deviceKey)
                newTransport.onDisconnected = { handleWiredLinkLost(newTransport) }
                AutoRecoveryPreferences.markPeripheralConnected(appContext)
                installControlStack(
                    appContext,
                    client,
                    newTransport.peripheralIdentity(),
                    ControlTransport.USB_CDC,
                )
            }
        }
        if (restoreBle) restoreBleAfterWired(appContext)
        return peripheralSnapshot()
    }

    /** 拔线：立即清理有线传输与指针栈，随后按主人绑定记录回退 BLE。 */
    internal fun detachWiredControl(context: Context): PeripheralStatusSnapshot {
        val appContext = context.applicationContext
        var wasWired: Boolean
        synchronized(lock) {
            wasWired = wiredSession != null
            if (wasWired) {
                closeWiredLocked()
                clearPointerStack()
                updatePeripheral {
                    disconnectedPeripheralSnapshot(it, "usb_unplugged").copy(
                        linkSummary = "USB 已断开",
                        lastError = "USB 控制通道已断开",
                    )
                }
            }
        }
        if (wasWired) restoreBleAfterWired(appContext)
        return peripheralSnapshot()
    }

    internal fun closeWiredLocked() {
        val active = wiredSession ?: return
        wiredSession = null
        active.transport.onDisconnected = null
        // client.close() closes the transport; markDisconnected keeps
        // resetOnReconnect so a BLE fallback first sends `reset`.
        runCatching { active.client.close() }
    }

    private fun handleWiredLinkLost(source: UsbCdcTransport) {
        if (wiredSession?.transport !== source) return
        val appContext = appContextProvider() ?: return
        reconnectExecutor.execute { runCatching { detachWiredControl(appContext) } }
    }

    /**
     * The wired client lost its authenticated session (a tagged `err auth` that
     * could not be retried mid-gesture, for example). The transport is still open,
     * so no `onDisconnected` fires and the old code kept reporting `usb_cdc`
     * forever. Publish the honest disconnected state, then reattach when the
     * device is still present or fall back to Bluetooth when it is gone.
     */
    private fun handleWiredSessionLost(source: UsbCdcTransport) {
        if (wiredSession?.transport !== source) return
        val appContext = appContextProvider() ?: return
        updatePeripheral { disconnectedPeripheralSnapshot(it, "usb_session_lost") }
        reconnectExecutor.execute {
            runCatching {
                if (synchronized(lock) { wiredSession?.transport !== source }) return@runCatching
                if (source.isAttached()) {
                    handleUsbAttached(appContext, null)
                    // A device that stays plugged but refuses a fresh handshake
                    // must not leave the phone with no control link at all.
                    val recovered = synchronized(lock) {
                        wiredSession != null || hasBleSession()
                    }
                    if (!recovered) restoreBleAfterWired(appContext)
                } else {
                    detachWiredControl(appContext)
                }
            }.onFailure { Log.w(TAG, "USB 有线会话恢复失败: ${it.message}") }
        }
    }

    private fun restoreBleAfterWired(context: Context) {
        val override = bleRestoreOverrideProvider()
        if (override != null) {
            override(context)
            return
        }
        if (runCatching { checkHasBondedPeripheral(context) }.getOrDefault(false)) {
            connectBle(context)
            return
        }
        updatePeripheral { it.copy(lastError = "USB 已断开，未发现已绑定的蓝牙外设") }
    }
    internal fun scheduleBluetoothReconnect(appContext: Context, reason: String) {
        reconnectExecutor.execute {
            runCatching {
                triggerAutoReconnectIfEligible(appContext, reason = reason)
            }.onFailure { Log.w(TAG, "蓝牙广播触发自动重连失败: ${it.message}") }
        }
    }

    fun triggerAutoReconnectIfEligible(
        context: Context,
        reason: String = "resume",
    ) {
        val appContext = context.applicationContext
        setAppContext(appContext)
        if (otaRunning.get() || connectInFlightCount() > 0) return
        if (!hasBluetoothConnectPerm(appContext)) return
        synchronized(lock) {
            if (wiredSession != null || hasClientOverride()) return
            if (peripheralSnapshot().connected && peripheralSnapshot().hidReady && activeClientConnected()) return
        }
        val hasBonded = checkHasBondedPeripheral(appContext)
        if (!AutoRecoveryPreferences.shouldAutoReconnectPeripheral(appContext, hasBonded)) {
            return
        }
        Log.i(TAG, "Triggering background peripheral auto-reconnect ($reason)")
        scheduleBackgroundReconnect(appContext, attempt = 0, delayMs = initialReconnectDelayMs())
    }

    internal fun scheduleBackgroundReconnect(
        appContext: Context,
        attempt: Int,
        delayMs: Long,
    ) {
        if (attempt >= BleAutoReconnectBackoff.MAX_BACKGROUND_ATTEMPTS) return
        val expectedGen: Long
        synchronized(lock) {
            if (otaRunning.get() || connectInFlightCount() > 0 || wiredSession != null || hasClientOverride()) return
            if (peripheralSnapshot().connected && peripheralSnapshot().hidReady && activeClientConnected()) return
            pendingReconnectCancel?.invoke()
            reconnectGeneration += 1
            expectedGen = reconnectGeneration
            val scheduler = autoReconnectScheduler ?: ::defaultScheduleReconnect
            pendingReconnectCancel = scheduler(delayMs) {
                runBackgroundReconnectAttempt(appContext, attempt, expectedGen)
            }
        }
    }

    private fun canContinueBackgroundReconnectLocked(
        expectedGen: Long,
        requireDisconnected: Boolean,
    ): Boolean {
        if (reconnectGeneration != expectedGen) return false
        if (otaRunning.get() || connectInFlightCount() > 0 || wiredSession != null || hasClientOverride()) return false
        val snap = peripheralSnapshot()
        return if (requireDisconnected) {
            !snap.connected
        } else {
            !(snap.connected && snap.hidReady && activeClientConnected())
        }
    }

    private fun runBackgroundReconnectAttempt(
        appContext: Context,
        attempt: Int,
        expectedGen: Long,
    ) {
        if (!synchronized(lock) { canContinueBackgroundReconnectLocked(expectedGen, requireDisconnected = false) }) return
        if (!hasBluetoothConnectPerm(appContext)) return
        val hasBonded = checkHasBondedPeripheral(appContext)
        if (!AutoRecoveryPreferences.shouldAutoReconnectPeripheral(appContext, hasBonded)) return
        if (!autoReconnectInFlight.compareAndSet(false, true)) return
        try {
            val connector = autoReconnectConnector ?: { ctx -> connectBle(ctx) }
            val snap = runCatching { connector(appContext) }.getOrNull()
            if (snap?.connected == true) {
                AutoRecoveryPreferences.markPeripheralConnected(appContext)
                synchronized(lock) { cancelBackgroundReconnectLocked() }
                return
            }
        } finally {
            autoReconnectInFlight.set(false)
        }
        val shouldRetry = synchronized(lock) {
            canContinueBackgroundReconnectLocked(expectedGen, requireDisconnected = true)
        }
        val nextAttempt = attempt + 1
        if (shouldRetry && nextAttempt < BleAutoReconnectBackoff.MAX_BACKGROUND_ATTEMPTS) {
            scheduleBackgroundReconnect(
                appContext = appContext,
                attempt = nextAttempt,
                delayMs = reconnectDelayForAttempt(nextAttempt),
            )
        }
    }

    private fun defaultScheduleReconnect(delayMs: Long, task: () -> Unit): () -> Unit {
        val future = reconnectExecutor.schedule(task, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        return { future.cancel(false) }
    }

    internal fun cancelBackgroundReconnectLocked() {
        reconnectGeneration += 1
        pendingReconnectCancel?.invoke()
        pendingReconnectCancel = null
    }

    internal fun hasBluetoothConnectPerm(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    internal fun checkHasBondedPeripheral(context: Context): Boolean =
        (bondedPeripheralChecker ?: { ctx ->
            runCatching { BleDeviceDiscovery(ctx).bondedCandidates().isNotEmpty() }.getOrDefault(false)
        })(context)

}
