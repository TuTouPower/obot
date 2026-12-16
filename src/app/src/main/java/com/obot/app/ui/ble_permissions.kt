package com.obot.app.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build

/**
 * BLE 绑板运行时授权：扫描与配对/连接是两组独立系统权限，缺任一组都只能得到空列表。
 *
 * - 扫描：Android 12+ 需 `BLUETOOTH_SCAN`（清单带 `neverForLocation`，不请求定位）；
 *   Android 11 没有该权限，扫描需要 `ACCESS_FINE_LOCATION` 且系统定位服务必须开启。
 * - 连接/配对：Android 12+ 需 `BLUETOOTH_CONNECT`；更低版本无该运行时权限
 *   （Android 11 由清单里的 `BLUETOOTH` / `BLUETOOTH_ADMIN` 普通权限覆盖）。
 */
internal object BlePermissions {
    fun scan(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun connect(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            emptyList()
        }

    /** 绑板同时要扫描列表与 `createBond()` 连接。 */
    fun bonding(): List<String> = (scan() + connect()).distinct()

    fun missing(context: Context, permissions: List<String>): List<String> =
        permissions.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    /** Android 11 只有系统定位服务开启时 BLE 扫描才会返回结果；Android 12+ 由 `neverForLocation` 豁免。 */
    fun requiresLocationServices(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S

    fun locationServicesEnabled(context: Context): Boolean {
        if (!requiresLocationServices()) return true
        val manager = context.getSystemService(LocationManager::class.java) ?: return false
        return runCatching { manager.isLocationEnabled }.getOrDefault(false)
    }

    /** 权限文案：Android 12+ 是「附近设备」，Android 11 是「精确定位」。 */
    fun scanPermissionLabel(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) "附近设备" else "精确定位"

    fun deniedMessage(action: String): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            "请允许「附近设备」蓝牙扫描与连接权限后再$action。"
        } else {
            "请允许「精确定位」权限（Android 11 扫描蓝牙必需）后再$action。"
        }

    /**
     * 二次拒绝后系统不再弹窗，只能去应用设置恢复。回调里 `shouldShowRequestPermissionRationale`
     * 为 false 即表示不再展示理由（MainActivity 的 BLUETOOTH_CONNECT 分支同判定）。
     */
    fun permanentlyDenied(activity: Activity, permissions: Collection<String>): Boolean =
        permissions.any { !activity.shouldShowRequestPermissionRationale(it) }
}
