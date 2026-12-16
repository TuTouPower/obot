package com.obot.app.ui

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** BLE 绑板权限门面：扫描与连接是两组独立权限，按 API 等级给出正确组合。 */
@RunWith(RobolectricTestRunner::class)
class BlePermissionsTest {
    @Test
    @Config(sdk = [33])
    fun `android 12 and above needs scan plus connect`() {
        assertEquals(listOf(Manifest.permission.BLUETOOTH_SCAN), BlePermissions.scan())
        assertEquals(listOf(Manifest.permission.BLUETOOTH_CONNECT), BlePermissions.connect())
        assertEquals(
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT),
            BlePermissions.bonding(),
        )
    }

    @Test
    @Config(sdk = [30])
    fun `android 11 falls back to fine location for scanning`() {
        assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), BlePermissions.scan())
        assertTrue("Android 11 没有 BLUETOOTH_CONNECT 运行时权限", BlePermissions.connect().isEmpty())
        assertEquals(
            listOf(Manifest.permission.ACCESS_FINE_LOCATION),
            BlePermissions.bonding(),
        )
    }

    @Test
    @Config(sdk = [30])
    fun `android 11 needs location services on and names fine location in messages`() {
        val context = RuntimeEnvironment.getApplication()
        assertTrue(BlePermissions.requiresLocationServices())
        val locationManager = context.getSystemService(android.location.LocationManager::class.java)
        shadowOf(locationManager).setLocationEnabled(true)
        assertTrue(BlePermissions.locationServicesEnabled(context))
        shadowOf(locationManager).setLocationEnabled(false)
        assertFalse(BlePermissions.locationServicesEnabled(context))

        assertEquals("精确定位", BlePermissions.scanPermissionLabel())
        assertTrue(BlePermissions.deniedMessage("绑板或选板").contains("精确定位"))
    }

    @Test
    @Config(sdk = [33])
    fun `android 12 skips location services and names nearby devices in messages`() {
        val context = RuntimeEnvironment.getApplication()
        assertFalse(BlePermissions.requiresLocationServices())
        assertTrue("API 31+ 由 neverForLocation 豁免定位", BlePermissions.locationServicesEnabled(context))
        assertEquals("附近设备", BlePermissions.scanPermissionLabel())
        assertTrue(BlePermissions.deniedMessage("绑板或选板").contains("附近设备"))
    }

    @Test
    @Config(sdk = [33])
    fun `missing reports exactly the ungranted permissions`() {
        val context = RuntimeEnvironment.getApplication()
        assertEquals(
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT),
            BlePermissions.missing(context, BlePermissions.bonding()),
        )
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_SCAN)
        assertEquals(
            listOf(Manifest.permission.BLUETOOTH_CONNECT),
            BlePermissions.missing(context, BlePermissions.bonding()),
        )
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        assertTrue(BlePermissions.missing(context, BlePermissions.bonding()).isEmpty())
    }
}
