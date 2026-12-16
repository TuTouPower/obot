package com.obot.app.service

import android.app.Notification
import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MicrophoneForegroundServiceTypeTest {

    @Test
    fun `service connection publishes bound state for bridge readiness`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        try {
            val service = controller.get()
            // 先落到断开态：断言的是「连接动作自身」必须广播 connected=true，
            // 而不是复用任何连接前残值，也不是依赖重复赋值。
            service.stopSharing()
            assertFalse(ObotAccessibilityService.state.value.connected)
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            assertTrue(ObotAccessibilityService.state.value.connected)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `microphone type is applied in the same startForeground call`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            assertTrue(service.setMicrophoneForeground(true))
            val applied = ReflectionHelpers.callInstanceMethod<Int>(
                shadowOf(service),
                "getForegroundServiceType",
            )
            assertEquals(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                applied,
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `non-standby capture end removes foreground and uses phone mic copy`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            service.stopSharing()
            assertTrue(service.setMicrophoneForeground(true))
            val during = shadowOf(service).lastForegroundNotification
            assertEquals(
                "欧宝手机麦收音中",
                during.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            )
            assertTrue(service.setMicrophoneForeground(false))
            assertTrue("非待命采集结束后必须退出前台服务", shadowOf(service).isForegroundStopped)
            assertTrue("非待命采集结束后必须移除常驻通知", shadowOf(service).notificationShouldRemoved)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `standby capture end keeps foreground service`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            service.startStandaloneStandby()
            assertTrue(service.setMicrophoneForeground(true))
            assertTrue(service.setMicrophoneForeground(false))
            assertFalse("待命态采集结束后仍须保持待命前台服务", shadowOf(service).isForegroundStopped)
        } finally {
            controller.destroy()
        }
    }
}
