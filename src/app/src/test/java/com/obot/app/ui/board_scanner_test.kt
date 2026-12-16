package com.obot.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanSettings
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 扫描失败必须回显真实原因：异步 `onScanFailed`、启动失败、运行期蓝牙关闭、权限撤销、
 * 定位服务关闭与硬件缺失都不能伪装成空列表。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BoardScannerTest {
    private class RecordingDriver : BoardScanDriver {
        var callback: ScanCallback? = null
        var stopped = false

        override fun start(settings: ScanSettings, callback: ScanCallback) {
            this.callback = callback
        }

        override fun stop(callback: ScanCallback) {
            stopped = true
        }
    }

    private fun app(): Application = RuntimeEnvironment.getApplication()

    /**
     * 生产默认读真实权限；Robolectric 默认全拒。用例统一先授权，
     * 需要「权限被拒」场景时再显式撤销或走 `driverFactory` 抛 `SecurityException` 的竞态分支。
     */
    @Before
    fun grantScanPermissions() {
        shadowOf(app()).grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
    }

    @SuppressLint("MissingPermission")
    private fun enabledAdapter(): BluetoothAdapter {
        val adapter = requireNotNull(BluetoothAdapter.getDefaultAdapter()) {
            "Robolectric 默认应提供蓝牙适配器替身"
        }
        shadowOf(adapter).setEnabled(true)
        return adapter
    }

    private fun scanner(
        driver: BoardScanDriver? = RecordingDriver(),
        adapter: BluetoothAdapter? = enabledAdapter(),
        locationEnabled: Boolean = true,
    ) = BoardBleScanner(
        context = app(),
        adapterProvider = { adapter },
        driverFactory = { driver },
        locationEnabledProvider = { locationEnabled },
        handler = Handler(Looper.getMainLooper()),
        scanTimeoutMs = 0L,
    )

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun `async scan failure delivers the real cause instead of an empty list`() {
        val driver = RecordingDriver()
        val scanner = scanner(driver)
        val failures = mutableListOf<BoardScanFailure>()
        val results = mutableListOf<List<BoardCandidate>>()

        scanner.scan(onFailure = { failures += it }, onResult = { results += it })
        requireNotNull(driver.callback).onScanFailed(
            ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED,
        )
        idle()

        assertEquals(listOf(BoardScanFailure.REGISTRATION_FAILED), failures)
        assertTrue("失败后不得再收到空候选列表", results.isEmpty())
        assertTrue("失败必须立即停止扫描并取消超时任务", driver.stopped)
        assertTrue(failures.single().userMessage().contains("注册失败"))
    }

    @Test
    fun `every scan failure code maps to a distinct honest message`() {
        val expected = linkedMapOf(
            ScanCallback.SCAN_FAILED_ALREADY_STARTED to BoardScanFailure.ALREADY_STARTED,
            ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED to BoardScanFailure.REGISTRATION_FAILED,
            ScanCallback.SCAN_FAILED_INTERNAL_ERROR to BoardScanFailure.INTERNAL_ERROR,
            ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED to BoardScanFailure.FEATURE_UNSUPPORTED,
            Int.MAX_VALUE to BoardScanFailure.INTERNAL_ERROR,
        )
        expected.forEach { (errorCode, want) ->
            val driver = RecordingDriver()
            var failure: BoardScanFailure? = null
            scanner(driver).scan(onFailure = { failure = it }, onResult = {})
            requireNotNull(driver.callback).onScanFailed(errorCode)
            assertEquals("errorCode=$errorCode", want, failure)
        }
        assertTrue(
            "各失败原因文案必须互不相同",
            BoardScanFailure.entries.map { it.userMessage() }.toSet().size == BoardScanFailure.entries.size,
        )
    }

    @Test
    fun `bluetooth switched off during the scan window is reported as bluetooth off`() {
        val adapter = enabledAdapter()
        val driver = RecordingDriver()
        val scanner = scanner(driver, adapter)
        var failure: BoardScanFailure? = null
        var delivered: List<BoardCandidate>? = null

        scanner.scan(onFailure = { failure = it }, onResult = { delivered = it })
        shadowOf(adapter).setEnabled(false)
        idle()

        assertEquals(BoardScanFailure.BLUETOOTH_OFF, failure)
        assertNull("中途关闭蓝牙不得回传空列表", delivered)
    }

    @Test
    fun `successful empty scan still reports an empty candidate list`() {
        val scanner = scanner()
        var failure: BoardScanFailure? = null
        var delivered: List<BoardCandidate>? = null

        scanner.scan(onFailure = { failure = it }, onResult = { delivered = it })
        idle()

        assertNull(failure)
        assertEquals(emptyList<BoardCandidate>(), delivered)
    }

    @Test
    fun `missing adapter is attributed to unavailable hardware`() {
        var failure: BoardScanFailure? = null
        scanner(driver = RecordingDriver(), adapter = null).scan(
            onFailure = { failure = it },
            onResult = {},
        )
        assertEquals(BoardScanFailure.BLUETOOTH_UNAVAILABLE, failure)
        assertTrue(failure!!.userMessage().contains("没有蓝牙硬件"))
    }

    @Test
    fun `disabled adapter is attributed to bluetooth off`() {
        val adapter = enabledAdapter()
        shadowOf(adapter).setEnabled(false)
        var failure: BoardScanFailure? = null
        scanner(driver = RecordingDriver(), adapter = adapter).scan(
            onFailure = { failure = it },
            onResult = {},
        )
        assertEquals(BoardScanFailure.BLUETOOTH_OFF, failure)
        assertTrue(failure!!.userMessage().contains("蓝牙未开启"))
    }

    @Test
    fun `security exception when obtaining the scan driver is attributed to permission denied`() {
        var failure: BoardScanFailure? = null
        BoardBleScanner(
            context = app(),
            adapterProvider = { enabledAdapter() },
            driverFactory = { throw SecurityException("Permission denied") },
            handler = Handler(Looper.getMainLooper()),
            scanTimeoutMs = 0L,
        ).scan(onFailure = { failure = it }, onResult = {})
        assertEquals(BoardScanFailure.PERMISSION_DENIED, failure)
        assertTrue(failure!!.userMessage().contains("权限被拒绝"))
    }

    @Test
    fun `missing scan permission before the scan starts is attributed to permission denied`() {
        shadowOf(app()).denyPermissions(Manifest.permission.BLUETOOTH_SCAN)
        val driver = RecordingDriver()
        var failure: BoardScanFailure? = null
        scanner(driver).scan(onFailure = { failure = it }, onResult = {})
        assertEquals(BoardScanFailure.PERMISSION_DENIED, failure)
        assertNull("未授权不得启动扫描", driver.callback)
    }

    @Test
    fun `scan permission revoked during the scan window is reported as permission denied`() {
        val driver = RecordingDriver()
        var failure: BoardScanFailure? = null
        var delivered: List<BoardCandidate>? = null
        BoardBleScanner(
            context = app(),
            adapterProvider = { enabledAdapter() },
            driverFactory = { driver },
            handler = Handler(Looper.getMainLooper()),
            scanTimeoutMs = 0L,
        ).scan(onFailure = { failure = it }, onResult = { delivered = it })

        shadowOf(app()).denyPermissions(Manifest.permission.BLUETOOTH_SCAN)
        idle()

        assertEquals(BoardScanFailure.PERMISSION_DENIED, failure)
        assertNull("窗口内撤销扫描权限不得回传空列表", delivered)
        assertTrue("归因失败必须停扫", driver.stopped)
    }

    @Test
    @Config(sdk = [30])
    fun `location services switched off during the scan window is reported as location guidance`() {
        var locationEnabled = true
        val driver = RecordingDriver()
        var failure: BoardScanFailure? = null
        var delivered: List<BoardCandidate>? = null
        BoardBleScanner(
            context = app(),
            adapterProvider = { enabledAdapter() },
            driverFactory = { driver },
            locationEnabledProvider = { locationEnabled },
            handler = Handler(Looper.getMainLooper()),
            scanTimeoutMs = 0L,
        ).scan(onFailure = { failure = it }, onResult = { delivered = it })

        locationEnabled = false
        idle()

        assertEquals(BoardScanFailure.LOCATION_SERVICES_OFF, failure)
        assertNull("窗口内关闭定位服务不得回传空列表", delivered)
        assertTrue("归因失败必须停扫", driver.stopped)
    }

    @Test
    fun `unavailable scan driver is attributed to start failed instead of empty list`() {
        var failure: BoardScanFailure? = null
        var delivered: List<BoardCandidate>? = null
        scanner(driver = null).scan(
            onFailure = { failure = it },
            onResult = { delivered = it },
        )
        assertEquals(BoardScanFailure.START_FAILED, failure)
        assertNull("启动失败不得回传空列表", delivered)
        assertTrue(failure!!.userMessage().contains("启动失败"))
    }

    @Test
    fun `non permission exception while starting is attributed to start failed`() {
        var failure: BoardScanFailure? = null
        BoardBleScanner(
            context = app(),
            adapterProvider = { enabledAdapter() },
            driverFactory = { throw IllegalStateException("scanner is dead") },
            handler = Handler(Looper.getMainLooper()),
            scanTimeoutMs = 0L,
        ).scan(onFailure = { failure = it }, onResult = {})
        assertEquals(BoardScanFailure.START_FAILED, failure)
    }

    /**
     * 两个真实入口（`BridgeHomeActivity`、`AgentSettingsActivity`）都用默认构造，即默认
     * `locationEnabledProvider` 读 `BlePermissions.locationServicesEnabled(context)`。
     * 本用例不注入该 provider，只替换适配器与扫描驱动，直接用系统定位开关两态驱动生产默认接线。
     */
    @Test
    @Config(sdk = [30])
    fun `production default location provider reports guidance when system location services are off`() {
        val locationManager = app().getSystemService(LocationManager::class.java)
        shadowOf(requireNotNull(locationManager)).setLocationEnabled(false)
        val driver = RecordingDriver()
        var failure: BoardScanFailure? = null
        var delivered: List<BoardCandidate>? = null

        BoardBleScanner(
            context = app(),
            adapterProvider = { enabledAdapter() },
            driverFactory = { driver },
            handler = Handler(Looper.getMainLooper()),
            scanTimeoutMs = 0L,
        ).scan(onFailure = { failure = it }, onResult = { delivered = it })

        assertEquals(
            "默认 provider 必须把关闭的定位服务归因为定位引导",
            BoardScanFailure.LOCATION_SERVICES_OFF,
            failure,
        )
        assertNull("定位服务关闭不得回传空列表", delivered)
        assertTrue("归因失败不得启动或必须停扫", driver.callback == null || driver.stopped)
    }

    @Test
    @Config(sdk = [30])
    fun `production default location provider allows scanning when system location services are on`() {
        val locationManager = app().getSystemService(LocationManager::class.java)
        shadowOf(requireNotNull(locationManager)).setLocationEnabled(true)
        val driver = RecordingDriver()
        var failure: BoardScanFailure? = null
        var delivered: List<BoardCandidate>? = null

        BoardBleScanner(
            context = app(),
            adapterProvider = { enabledAdapter() },
            driverFactory = { driver },
            handler = Handler(Looper.getMainLooper()),
            scanTimeoutMs = 0L,
        ).scan(onFailure = { failure = it }, onResult = { delivered = it })
        idle()

        assertNull("定位服务开启时不得误报定位失败", failure)
        assertEquals(emptyList<BoardCandidate>(), delivered)
    }

    @Test
    @Config(sdk = [30])
    fun `android 11 without location services reports location guidance`() {
        var failure: BoardScanFailure? = null
        BoardBleScanner(
            context = app(),
            adapterProvider = { enabledAdapter() },
            driverFactory = { RecordingDriver() },
            locationEnabledProvider = { false },
            handler = Handler(Looper.getMainLooper()),
            scanTimeoutMs = 0L,
        ).scan(onFailure = { failure = it }, onResult = {})
        assertEquals(BoardScanFailure.LOCATION_SERVICES_OFF, failure)
        assertTrue(failure!!.userMessage().contains("定位"))
        assertTrue(
            "Android 11 权限文案应指向精确定位",
            BoardScanFailure.PERMISSION_DENIED.userMessage().contains("精确定位"),
        )
    }
}
