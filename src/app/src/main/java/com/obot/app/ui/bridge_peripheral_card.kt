package com.obot.app.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.widget.TextViewCompat
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.obot.app.R
import com.obot.app.agent.PeripheralStatusSnapshot
import com.obot.app.agent.PeripheralUnpairCoordinator
import com.obot.app.agent.deriveBoardIdFromMac
import com.obot.app.bridge.BleDeviceDiscovery
import com.obot.app.bridge.BundledFirmwareComparator
import com.obot.app.bridge.BundledFirmwareComparison
import com.obot.app.bridge.BundledFirmwareManifest
import com.obot.app.bridge.ControlTransport
import com.obot.app.bridge.FirmwareUpdateAvailability
import com.obot.app.bridge.HidMode

/**
 * 单一连接类型分类：先判 `mode`，仅 `mode` 未知时回退 `transport`。
 * 冲突快照（如残留 `USB_CDC` 而 `mode=BLE_ABS`）只允许一处分类，
 * 避免摘要、断开按钮、信号行与就绪判定各行其是。
 */
internal enum class PanelLinkKind { USB_CDC, BLE_GATT, UNKNOWN }

internal fun panelLinkKind(snapshot: PeripheralStatusSnapshot): PanelLinkKind = when {
    snapshot.mode == HidMode.USB_ABS -> PanelLinkKind.USB_CDC
    snapshot.mode == HidMode.BLE_ABS || snapshot.mode == HidMode.BLE_REL -> PanelLinkKind.BLE_GATT
    snapshot.transport == ControlTransport.USB_CDC -> PanelLinkKind.USB_CDC
    snapshot.transport == ControlTransport.BLE_GATT -> PanelLinkKind.BLE_GATT
    else -> PanelLinkKind.UNKNOWN
}

internal fun isUsbLink(snapshot: PeripheralStatusSnapshot): Boolean =
    panelLinkKind(snapshot) == PanelLinkKind.USB_CDC

internal fun isBleLink(snapshot: PeripheralStatusSnapshot): Boolean =
    panelLinkKind(snapshot) == PanelLinkKind.BLE_GATT

internal enum class PeripheralDotTone { NONE, GREY, GREEN }

internal enum class PeripheralCardState {
    UNBOUND,
    BOUND_DISCONNECTED,
    CONNECTED_BLE,
    CONNECTED_USB,
    CONNECTED_OTHER,
}

internal data class BoundBoardInfo(
    val boardId: String,
    val tail: String,
    val address: String,
)

internal data class PeripheralCardModel(
    val state: PeripheralCardState,
    val cardVisible: Boolean,
    val dotTone: PeripheralDotTone,
    val statusText: String,
    val statusConnectedColor: Boolean,
    val showConnect: Boolean,
    val showDisconnect: Boolean,
    val showUnpair: Boolean,
    val showPairingActions: Boolean,
    val showFirmwareUpgrade: Boolean,
    val boundBoard: BoundBoardInfo?,
)

internal fun extractBoardTail(boardName: String): String =
    boardName.split('-').lastOrNull()?.takeIf { it.length in 2..12 } ?: boardName

internal fun evaluateFirmwareUpgrade(
    snapshot: PeripheralStatusSnapshot,
    bundledManifests: Map<String, BundledFirmwareManifest>,
): BundledFirmwareComparison = BundledFirmwareComparator.compare(
    peripheralVersion = snapshot.fwVersion,
    manifest = bundledManifests[snapshot.boardProfile],
    boardProfile = snapshot.boardProfile,
)

@SuppressLint("MissingPermission")
private fun deviceBoardId(device: BluetoothDevice): String {
    val name = runCatching { device.name }.getOrNull().orEmpty()
    val addr = runCatching { device.address }.getOrNull().orEmpty()
    return name.takeIf { it.startsWith("obot-") } ?: deriveBoardIdFromMac(addr)
}

@SuppressLint("MissingPermission")
private fun findMatchingBondedDevice(
    activeBonded: List<BluetoothDevice>,
    snapshot: PeripheralStatusSnapshot,
    lastRememberedAddress: String?,
): BluetoothDevice? {
    val snapMac = PeripheralUnpairCoordinator.normalizeBleMac(snapshot.deviceAddress)
    val lastMac = PeripheralUnpairCoordinator.normalizeBleMac(lastRememberedAddress)
    val preferredBoardId = snapshot.boardId.ifBlank { snapshot.deviceName }
    return activeBonded.firstOrNull { dev -> snapMac != null && dev.address.equals(snapMac, ignoreCase = true) }
        ?: activeBonded.firstOrNull { dev -> lastMac != null && dev.address.equals(lastMac, ignoreCase = true) }
        ?: activeBonded.firstOrNull { dev ->
            preferredBoardId.isNotBlank() && deviceBoardId(dev).equals(preferredBoardId, ignoreCase = true)
        }
        ?: activeBonded.firstOrNull()
}

/**
 * 离线态已绑板唯一真相源为系统当前活跃蓝牙绑定列表（`activeBonded`）：
 * 无活跃蓝牙绑定时一律返回 null，绝不凭 USB 拔线或已取消配对的陈旧快照伪造「已绑未连」态；
 * 有绑定时板号与 MAC 严格来自同一台 `BluetoothDevice`，防止跨板错配。
 */
@SuppressLint("MissingPermission")
internal fun resolveBoundBoardInfo(
    snapshot: PeripheralStatusSnapshot,
    bondedDevices: List<BluetoothDevice>,
    lastRememberedAddress: String? = null,
    ignoredRemovedAddresses: Set<String> = emptySet(),
): BoundBoardInfo? {
    val activeBonded = bondedDevices.filter { dev ->
        val addr = runCatching { dev.address }.getOrNull().orEmpty().uppercase()
        addr.isNotBlank() && addr !in ignoredRemovedAddresses
    }
    val device = findMatchingBondedDevice(activeBonded, snapshot, lastRememberedAddress) ?: return null
    val boardId = deviceBoardId(device)
    val address = runCatching { device.address }.getOrNull().orEmpty().uppercase()
    return BoundBoardInfo(boardId = boardId, tail = extractBoardTail(boardId), address = address)
}

internal fun resolvePeripheralCardModel(
    snapshot: PeripheralStatusSnapshot,
    preflight: BluetoothPreflightState,
    bondedDevices: List<BluetoothDevice>,
    bundledManifests: Map<String, BundledFirmwareManifest>,
    lastRememberedAddress: String? = null,
    ignoredRemovedAddresses: Set<String> = emptySet(),
): PeripheralCardModel = if (!snapshot.connected) {
    resolveDisconnectedCardModel(snapshot, preflight, bondedDevices, lastRememberedAddress, ignoredRemovedAddresses)
} else {
    resolveConnectedCardModel(snapshot, bondedDevices, bundledManifests, ignoredRemovedAddresses)
}

private fun resolveDisconnectedCardModel(
    snapshot: PeripheralStatusSnapshot,
    preflight: BluetoothPreflightState,
    bondedDevices: List<BluetoothDevice>,
    lastRememberedAddress: String?,
    ignoredRemovedAddresses: Set<String>,
): PeripheralCardModel {
    val preflightReady = preflight == BluetoothPreflightState.READY
    val bound = resolveBoundBoardInfo(snapshot, bondedDevices, lastRememberedAddress, ignoredRemovedAddresses)
    return if (bound != null) {
        PeripheralCardModel(
            state = PeripheralCardState.BOUND_DISCONNECTED, cardVisible = preflightReady,
            dotTone = PeripheralDotTone.GREY, statusText = "未连接 · 已绑板 ${bound.boardId}",
            statusConnectedColor = false, showConnect = true,
            showDisconnect = false, showUnpair = true, showPairingActions = false,
            showFirmwareUpgrade = false, boundBoard = bound,
        )
    } else {
        PeripheralCardModel(
            state = PeripheralCardState.UNBOUND, cardVisible = preflightReady,
            dotTone = PeripheralDotTone.NONE, statusText = "未连接",
            statusConnectedColor = false, showConnect = false,
            showDisconnect = false, showUnpair = false, showPairingActions = preflightReady,
            showFirmwareUpgrade = false, boundBoard = null,
        )
    }
}

private fun resolveConnectedCardModel(
    snapshot: PeripheralStatusSnapshot,
    bondedDevices: List<BluetoothDevice>,
    bundledManifests: Map<String, BundledFirmwareManifest>,
    ignoredRemovedAddresses: Set<String>,
): PeripheralCardModel {
    val linkKind = panelLinkKind(snapshot)
    val state = when (linkKind) {
        PanelLinkKind.BLE_GATT -> PeripheralCardState.CONNECTED_BLE
        PanelLinkKind.USB_CDC -> PeripheralCardState.CONNECTED_USB
        PanelLinkKind.UNKNOWN -> PeripheralCardState.CONNECTED_OTHER
    }
    val statusText = formatConnectedSummary(linkKind, snapshot)
    val comparison = evaluateFirmwareUpgrade(snapshot, bundledManifests)
    // 仅当内置版本高于外设（有新版）且已连接时显示升级按钮；同版/更新/未知均不显示。
    val showUpgrade = comparison.availability == FirmwareUpdateAvailability.UPDATE_AVAILABLE
    val bound = resolveConnectedBoundInfo(snapshot, bondedDevices, ignoredRemovedAddresses)
    return PeripheralCardModel(
        state = state, cardVisible = true, dotTone = PeripheralDotTone.GREEN,
        statusText = statusText, statusConnectedColor = true,
        showConnect = false, showDisconnect = true, showUnpair = true,
        showPairingActions = false, showFirmwareUpgrade = showUpgrade,
        boundBoard = bound,
    )
}

private fun formatConnectedSummary(linkKind: PanelLinkKind, snapshot: PeripheralStatusSnapshot): String = when (linkKind) {
    PanelLinkKind.USB_CDC -> "USB 有线直连 · ${snapshot.boardId.ifBlank { snapshot.linkSummary }}"
    PanelLinkKind.BLE_GATT -> {
        val name = snapshot.boardId.ifBlank { snapshot.deviceName }.ifBlank { snapshot.linkSummary }
        val fwVersion = snapshot.fwVersion.trim().removePrefix("v").removePrefix("V")
        if (fwVersion.isEmpty()) "蓝牙已连接 · $name" else "蓝牙已连接 · $name · v$fwVersion"
    }
    PanelLinkKind.UNKNOWN -> "已连接 · ${snapshot.boardId.ifBlank { snapshot.linkSummary }}"
}

@SuppressLint("MissingPermission")
private fun resolveConnectedBoundInfo(
    snapshot: PeripheralStatusSnapshot,
    bondedDevices: List<BluetoothDevice>,
    ignoredRemovedAddresses: Set<String>,
): BoundBoardInfo? {
    val bleMac = PeripheralUnpairCoordinator.normalizeBleMac(snapshot.deviceAddress)
    val boardId = snapshot.boardId.ifBlank { snapshot.deviceName }
    if (bleMac != null) {
        return BoundBoardInfo(boardId = boardId, tail = extractBoardTail(boardId), address = bleMac)
    }
    // USB 链路 snapshot.deviceAddress 为 "usb:<id>"：仅按同板 boardId 精确匹配蓝牙绑定 MAC，不串板也不传伪 MAC。
    val matchedMac = if (boardId.isNotBlank()) {
        bondedDevices.firstOrNull { dev ->
            val addr = runCatching { dev.address }.getOrNull().orEmpty().uppercase()
            addr.isNotBlank() && addr !in ignoredRemovedAddresses &&
                deviceBoardId(dev).equals(boardId, ignoreCase = true)
        }?.let { runCatching { it.address }.getOrNull().orEmpty().uppercase() }.orEmpty()
    } else {
        ""
    }
    return boardId.takeIf { it.isNotBlank() }?.let { BoundBoardInfo(it, extractBoardTail(it), matchedMac) }
}

private fun View.setVisible(visible: Boolean) {
    visibility = if (visible) View.VISIBLE else View.GONE
}

internal fun bindPeripheralCardViews(
    activity: AppCompatActivity,
    model: PeripheralCardModel,
    unpairInFlight: Boolean = false,
) {
    activity.findViewById<View>(R.id.cardBridgePeripheral).setVisible(model.cardVisible)
    activity.findViewById<View>(R.id.tvBridgePeripheralTitle).setVisible(model.cardVisible)
    bindPeripheralDot(activity, model.dotTone)

    activity.findViewById<TextView>(R.id.tvBridgePeripheralStatus).apply {
        text = model.statusText
        setTextColor(
            activity.getColor(if (model.statusConnectedColor) R.color.status_ready_fg else R.color.text_secondary),
        )
    }
    activity.findViewById<View>(R.id.rowBridgeBoundActions)
        .setVisible(model.showConnect || model.showDisconnect || model.showUnpair || model.showFirmwareUpgrade)
    val btnConnect = activity.findViewById<Button>(R.id.btnBridgeConnect)
    val btnUpgrade = activity.findViewById<Button>(R.id.btnBridgeFirmwareUpgrade)
    val btnDisconnect = activity.findViewById<Button>(R.id.btnBridgeDisconnect)
    val btnUnpair = activity.findViewById<Button>(R.id.btnBridgeUnpair)
    btnConnect.setVisible(model.showConnect); btnConnect.isEnabled = !unpairInFlight
    btnUpgrade.setVisible(model.showFirmwareUpgrade); btnUpgrade.isEnabled = !unpairInFlight
    btnDisconnect.setVisible(model.showDisconnect); btnDisconnect.isEnabled = !unpairInFlight
    btnUnpair.setVisible(model.showUnpair); btnUnpair.isEnabled = !unpairInFlight
    activity.findViewById<View>(R.id.rowBridgePairingActions).setVisible(model.showPairingActions)
}

private fun bindPeripheralDot(activity: AppCompatActivity, tone: PeripheralDotTone) {
    val dot = activity.findViewById<View>(R.id.vBridgePeripheralDot)
    dot.setVisible(tone != PeripheralDotTone.NONE)
    if (tone == PeripheralDotTone.NONE) return
    val colorRes = if (tone == PeripheralDotTone.GREEN) R.color.status_ready_fg else R.color.text_muted
    dot.backgroundTintList = ColorStateList.valueOf(activity.getColor(colorRes))
}

internal fun showUnpairBoardDialog(
    activity: AppCompatActivity,
    connected: Boolean,
    onConfirm: () -> Unit,
) {
    val message = if (connected) {
        "确认解绑当前外设？确认后将清除本机与板端绑定，并让板子重新开放配对窗。"
    } else {
        "确认解绑已绑定的外设？将尝试通知板子重开配对窗并清除本机绑定记录。"
    }
    AlertDialog.Builder(activity)
        .setTitle("解绑外设？")
        .setMessage(message)
        .setNegativeButton("取消", null)
        .setPositiveButton("确认解绑") { _, _ -> onConfirm() }
        .show()
}

internal fun buildBondStateReceiver(
    onBonded: (String) -> Unit,
    onBondCleared: (String) -> Unit,
): BroadcastReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
        val device = IntentCompat.getParcelableExtra(
            intent,
            BluetoothDevice.EXTRA_DEVICE,
            BluetoothDevice::class.java,
        ) ?: return
        val address = runCatching { device.address }.getOrNull().orEmpty().uppercase()
        val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
        when (state) {
            BluetoothDevice.BOND_BONDED -> onBonded(address)
            BluetoothDevice.BOND_NONE -> onBondCleared(address)
        }
    }
}

@SuppressLint("MissingPermission")
internal fun collectRemovedBondAddresses(
    context: Context,
    targetAddress: String?,
    boardId: String?,
): Set<String> = buildSet {
    val bleMac = PeripheralUnpairCoordinator.normalizeBleMac(targetAddress)
    if (bleMac != null) add(bleMac)
    PeripheralUnpairCoordinator.resolveBleBondTargets(context, bleMac, boardId)
        .orEmpty()
        .mapNotNull { runCatching { it.address }.getOrNull()?.uppercase() }
        .forEach { add(it) }
}

@SuppressLint("MissingPermission")
internal fun showBoardCandidatesSheet(
    activity: AppCompatActivity,
    boardScanner: BoardBleScanner,
    hint: String,
    previousSheet: BottomSheetDialog?,
    onSheetShown: (BottomSheetDialog) -> Unit,
    onSheetDismissed: (BottomSheetDialog) -> Unit,
    onSelectAddress: (String) -> Unit,
) {
    val sheet = BottomSheetDialog(activity, R.style.Theme_Obot_BottomSheet)
    val density = activity.resources.displayMetrics.density
    fun dp(value: Int) = (value * density).toInt()
    val list = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(20))
    }
    list.addView(TextView(activity).apply {
        text = "蓝牙设备"
        textSize = 20f
        setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    })
    val message = TextView(activity).apply {
        text = hint
        textSize = 13f
        setTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
        setPadding(0, dp(4), 0, 0)
    }
    list.addView(message)
    val progress = ProgressBar(activity).apply {
        isIndeterminate = true
        val params = LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        params.topMargin = dp(12)
        layoutParams = params
    }
    list.addView(progress)
    sheet.setContentView(ScrollView(activity).apply { addView(list) })
    previousSheet?.dismiss()
    onSheetShown(sheet)
    sheet.setOnDismissListener { onSheetDismissed(sheet) }
    sheet.show()
    val bonded = runCatching {
        BoardCandidates.bondedCandidates(
            BleDeviceDiscovery(activity).bondedCandidates().map { device -> device.name to device.address },
        )
    }.getOrDefault(emptyList())
    boardScanner.scan(
        onFailure = { failure ->
            if (sheet.isShowing) {
                progress.visibility = View.GONE
                message.text = failure.userMessage()
            }
        },
    ) { candidates ->
        if (!sheet.isShowing || activity.isDestroyed) return@scan
        progress.visibility = View.GONE
        val merged = BoardCandidates.merge(candidates, bonded)
        message.text = if (merged.isEmpty()) "未发现 obot 设备，请确认配对窗口已打开。" else "选择要连接的设备"
        merged.forEach { candidate ->
            list.addView(styledBoardCandidateButton(activity, candidate) {
                sheet.dismiss()
                onSelectAddress(candidate.address)
            })
        }
    }
}

/** 选板候选行：淡绿圆角底 + 蓝牙图标 + 左对齐正常大小写文本，与面板卡片风格一致。 */
internal fun styledBoardCandidateButton(
    activity: AppCompatActivity,
    candidate: BoardCandidate,
    onClick: () -> Unit,
): Button {
    val density = activity.resources.displayMetrics.density
    val signal = if (candidate.rssi == BoardCandidates.BONDED_RSSI) "已配对" else "${candidate.rssi} dBm"
    return Button(activity).apply {
        val params = LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        params.topMargin = (10 * density).toInt()
        layoutParams = params
        text = "${candidate.name} · $signal"
        contentDescription = text
        isAllCaps = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        textSize = 15f
        setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        background = ContextCompat.getDrawable(activity, R.drawable.bg_board_candidate)
        val icon = ContextCompat.getDrawable(activity, R.drawable.ic_bridge_bluetooth)?.mutate()
        icon?.setTint(ContextCompat.getColor(activity, R.color.brand_primary_dark))
        TextViewCompat.setCompoundDrawablesRelativeWithIntrinsicBounds(
            this, icon, null, null, null,
        )
        compoundDrawablePadding = (10 * density).toInt()
        setOnClickListener { onClick() }
    }
}
