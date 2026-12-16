package com.obot.app.agent

import android.Manifest
import android.content.Intent
import android.location.LocationManager
import android.os.Environment
import com.obot.app.api.ApiCameraCaptureResult
import com.obot.app.api.ApiDialResult
import com.obot.app.api.ApiLocationResult
import org.junit.After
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
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * t0184 宿主层：相机/定位/拨号的系统边界替身（拍照后端与定位取数器为既有测试接缝，
 * 权限、校验、落盘与意图分发均为生产逻辑真实执行）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StandaloneAgentHostDeviceCapsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val captureCalls = AtomicInteger(0)
    private val fetchCalls = AtomicInteger(0)
    private var fetchSawFine: Boolean? = null

    @Before
    fun setUp() {
        StandaloneAgentHost.cameraPhotoCapture = {
            captureCalls.incrementAndGet()
            "jpeg-bytes".toByteArray()
        }
        StandaloneAgentHost.currentLocationFetcher = { _, fine ->
            fetchCalls.incrementAndGet()
            fetchSawFine = fine
            ApiLocationResult.Located(30.2741, 120.1551, 25f, 1796910000000L)
        }
    }

    @After
    fun tearDown() {
        StandaloneAgentHost.resetForTest()
    }

    @Test
    fun `capture without camera permission is missing and never invokes backend`() {
        val result = StandaloneAgentHost.capturePhoto(app)
        assertEquals(ApiCameraCaptureResult.Missing("camera_capture"), result)
        assertEquals(0, captureCalls.get())
    }

    @Test
    fun `capture with permission writes file to app download dir`() {
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)

        val result = StandaloneAgentHost.capturePhoto(app)
        assertTrue(result is ApiCameraCaptureResult.Captured)
        val captured = result as ApiCameraCaptureResult.Captured
        assertEquals(1, captureCalls.get())
        assertTrue(captured.path.startsWith("app/capture-"))
        assertTrue(captured.path.endsWith(".jpg"))
        assertEquals(10L, captured.sizeBytes)

        val dir = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)!!
        val written = File(dir, captured.path.removePrefix("app/"))
        assertEquals("jpeg-bytes", written.readText())
    }

    @Test
    fun `capture backend failure surfaces as failed`() {
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        StandaloneAgentHost.cameraPhotoCapture = { null }

        val dir = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)!!
        val before = dir.listFiles()?.map { it.name }?.toSet().orEmpty()
        val result = StandaloneAgentHost.capturePhoto(app)
        assertTrue(result is ApiCameraCaptureResult.Failed)
        val after = dir.listFiles()?.map { it.name }?.toSet().orEmpty()
        assertEquals(before, after)
    }

    @Test
    fun `location without any permission is missing and never fetches`() {
        val result = StandaloneAgentHost.currentLocation(app)
        assertEquals(ApiLocationResult.Missing("location_fine"), result)
        assertEquals(0, fetchCalls.get())
    }

    @Test
    fun `coarse only fetches coarse and fine fetches fine`() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        val coarse = StandaloneAgentHost.currentLocation(app)
        assertTrue(coarse is ApiLocationResult.Located)
        assertEquals(false, fetchSawFine)
        assertEquals(30.2741, (coarse as ApiLocationResult.Located).latitude, 0.0001)

        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val fine = StandaloneAgentHost.currentLocation(app)
        assertTrue(fine is ApiLocationResult.Located)
        assertEquals(true, fetchSawFine)
        val located = fine as ApiLocationResult.Located
        assertEquals(25f, located.accuracyMeters, 0.001f)
        assertEquals(1796910000000L, located.timeMs)
    }

    @Test
    fun `location services off is unavailable without fetching`() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val manager = app.getSystemService(LocationManager::class.java)
        shadowOf(manager).setLocationEnabled(false)
        try {
            val result = StandaloneAgentHost.currentLocation(app)
            assertTrue(result is ApiLocationResult.Unavailable)
            assertEquals(0, fetchCalls.get())
        } finally {
            shadowOf(manager).setLocationEnabled(true)
        }
    }

    @Test
    fun `dial validates number before permission and launches call intent when granted`() {
        assertEquals(ApiDialResult.InvalidNumber, StandaloneAgentHost.dialPhone(app, ""))
        assertEquals(ApiDialResult.InvalidNumber, StandaloneAgentHost.dialPhone(app, "abc"))
        assertEquals(ApiDialResult.InvalidNumber, StandaloneAgentHost.dialPhone(app, "12a3"))

        assertEquals(
            ApiDialResult.Missing("call_phone"),
            StandaloneAgentHost.dialPhone(app, "13800000000"),
        )
        assertNull(shadowOf(app).nextStartedActivity)

        shadowOf(app).grantPermissions(Manifest.permission.CALL_PHONE)
        assertEquals(ApiDialResult.Launched, StandaloneAgentHost.dialPhone(app, "13800000000"))
        val intent: Intent? = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_CALL, intent?.action)
        assertEquals("tel:13800000000", intent?.dataString)

        // # 在 tel URI 中须编码，否则 Uri.parse 于 fragment 处截断号码。
        assertEquals(ApiDialResult.Launched, StandaloneAgentHost.dialPhone(app, "138#123"))
        val hashIntent: Intent? = shadowOf(app).nextStartedActivity
        assertEquals("tel:138%23123", hashIntent?.dataString)
    }
}
