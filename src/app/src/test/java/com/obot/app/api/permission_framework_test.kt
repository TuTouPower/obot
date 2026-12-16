package com.obot.app.api

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** t0180 框架纯逻辑：媒体范围判定与缺权结构由 checker 注入驱动，不触达系统。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PermissionFrameworkTest {
    private fun checker(granted: Set<String>): (String) -> Boolean = { it in granted }

    @Test
    fun `no media permission at all yields null scope`() {
        assertNull(MediaPermissions.scope(checker(emptySet()), sdkInt = 33))
        assertNull(MediaPermissions.scope(checker(emptySet()), sdkInt = 34))
    }

    @Test
    fun `full media grants yield all_visible on sdk33 and legacy storage on sdk32`() {
        val full33 = setOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_AUDIO,
        )
        assertEquals("all_visible", MediaPermissions.scope(checker(full33), sdkInt = 33))
        assertEquals(
            "all_visible",
            MediaPermissions.scope(
                checker(setOf(Manifest.permission.READ_EXTERNAL_STORAGE)),
                sdkInt = 32,
            ),
        )
    }

    @Test
    fun `partial grants and visual selected yield partial_visible`() {
        assertEquals(
            "partial_visible",
            MediaPermissions.scope(
                checker(setOf(Manifest.permission.READ_MEDIA_IMAGES)),
                sdkInt = 33,
            ),
        )
        assertEquals(
            "partial_visible",
            MediaPermissions.scope(
                checker(setOf(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)),
                sdkInt = 34,
            ),
        )
        // Android 13 无部分照片授权概念，视觉权限未授予时只有存储权限计数。
        assertNull(
            MediaPermissions.scope(
                checker(setOf(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)),
                sdkInt = 33,
            ),
        )
    }

    @Test
    fun `canRead honors self written mime permission and partial photos`() {
        val imagesOnly = checker(setOf(Manifest.permission.READ_MEDIA_IMAGES))
        assertTrue(MediaPermissions.canRead(imagesOnly, 33, selfWritten = true, mime = "video/mp4"))
        assertTrue(MediaPermissions.canRead(imagesOnly, 33, selfWritten = false, mime = "image/png"))
        assertFalse(MediaPermissions.canRead(imagesOnly, 33, selfWritten = false, mime = "video/mp4"))
        assertFalse(MediaPermissions.canRead(imagesOnly, 33, selfWritten = false, mime = "audio/mpeg"))

        val visualOnly = checker(setOf(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED))
        assertTrue(MediaPermissions.canRead(visualOnly, 34, selfWritten = false, mime = "image/png"))
        assertFalse(MediaPermissions.canRead(visualOnly, 34, selfWritten = false, mime = "video/mp4"))
        assertFalse(MediaPermissions.canRead(visualOnly, 33, selfWritten = false, mime = "image/png"))
    }

    @Test
    fun `registry specs and missing json carry scheme A fields`() {
        // media_partial 自 Android 14 起才注册；拉起走图片权限配对重选。
        assertEquals(
            listOf(
                "media_images", "media_video", "media_audio",
                "files_all", "contacts_read", "sms_read",
                "camera_capture", "location_fine", "location_coarse",
                "call_phone", "notification_listener", "microphone_record",
            ),
            PermissionRegistry.specs(sdkInt = 33).map { it.id },
        )
        assertEquals(
            listOf(
                "media_images", "media_video", "media_audio", "media_partial",
                "files_all", "contacts_read", "sms_read",
                "camera_capture", "location_fine", "location_coarse",
                "call_phone", "notification_listener", "microphone_record",
            ),
            PermissionRegistry.specs(sdkInt = 34).map { it.id },
        )
        val notificationSpec = PermissionRegistry.spec("notification_listener", sdkInt = 33)!!
        assertEquals(PermissionAuthType.SPECIAL_SETTINGS, notificationSpec.authType)
        val filesSpec = PermissionRegistry.spec("files_all", sdkInt = 33)!!
        assertEquals(PermissionAuthType.SPECIAL_SETTINGS, filesSpec.authType)
        assertEquals(
            android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            filesSpec.authTarget,
        )
        val specs = PermissionRegistry.specs(sdkInt = 34)
        assertTrue(
            specs.filter { it.id != "files_all" && it.id != "notification_listener" }
                .all { it.authType == PermissionAuthType.RUNTIME_DIALOG },
        )
        val partialSpec = PermissionRegistry.spec("media_partial", sdkInt = 34)!!
        assertEquals(
            listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED),
            PermissionRegistry.launchPermissions(partialSpec, sdkInt = 34),
        )
        assertNull(PermissionRegistry.spec("media_partial", sdkInt = 33))

        val statuses = PermissionRegistry.statuses(
            checker(setOf(Manifest.permission.READ_MEDIA_IMAGES)),
            sdkInt = 33,
        )
        assertEquals(true, statuses.first { it.spec.id == "media_images" }.granted)
        assertEquals(false, statuses.first { it.spec.id == "media_video" }.granted)

        val spec = PermissionRegistry.spec("media_images", sdkInt = 33)!!
        val missing = PermissionRegistry.missingJson(spec)
        assertEquals(false, missing.getBoolean("ok"))
        assertEquals("PERMISSION_REQUIRED", missing.getString("error_code"))
        assertEquals("media_images", missing.getString("permission"))
        assertEquals("media_list", missing.getString("capability"))
        assertEquals(false, missing.getBoolean("granted"))
        assertEquals("runtime_dialog", missing.getString("auth_type"))
        assertEquals(Manifest.permission.READ_MEDIA_IMAGES, missing.getString("auth_target"))
        assertTrue(missing.getString("hint").isNotBlank())

        assertNull(PermissionRegistry.spec("nope", sdkInt = 33))
    }
    @Test
    fun `microphone record spec is registered with unified missing shape`() {
        val spec = PermissionRegistry.spec("microphone_record", sdkInt = 33)!!
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), spec.permissions)
        assertEquals(PermissionAuthType.RUNTIME_DIALOG, spec.authType)

        val denied = PermissionRegistry.statuses(checker(emptySet()), sdkInt = 33)
            .first { it.spec.id == "microphone_record" }
        assertFalse(denied.granted)
        val granted = PermissionRegistry.statuses(
            checker(setOf(Manifest.permission.RECORD_AUDIO)),
            sdkInt = 33,
        ).first { it.spec.id == "microphone_record" }
        assertTrue(granted.granted)

        val missing = PermissionRegistry.missingJson(spec)
        assertEquals("PERMISSION_REQUIRED", missing.getString("error_code"))
        assertEquals("microphone_record", missing.getString("permission"))
        assertEquals("voice_listen_phone_mic", missing.getString("capability"))
        assertFalse(missing.getBoolean("granted"))
        assertEquals("runtime_dialog", missing.getString("auth_type"))
        assertEquals(Manifest.permission.RECORD_AUDIO, missing.getString("auth_target"))
    }

    @Test
    fun `minimal mode filters full-only microphone permission from specs spec and statuses`() {
        val minimalIds = PermissionRegistry.specs(sdkInt = 33, minimalMode = true).map { it.id }
        assertEquals(11, minimalIds.size)
        assertFalse(minimalIds.contains("microphone_record"))
        listOf(
            "media_images", "media_video", "media_audio",
            "files_all", "contacts_read", "sms_read", "camera_capture",
            "location_fine", "location_coarse", "call_phone", "notification_listener",
        ).forEach { assertTrue("极简模式应保留 $it", minimalIds.contains(it)) }
        assertEquals(null, PermissionRegistry.spec("microphone_record", sdkInt = 33, minimalMode = true))
        assertTrue(
            PermissionRegistry.statuses(checker(emptySet()), sdkInt = 33, minimalMode = true)
                .none { it.spec.id == "microphone_record" },
        )
        // 全功能模式保持完整 12 项（含麦克风录音）。
        assertTrue(PermissionRegistry.specs(sdkInt = 33, minimalMode = false).any { it.id == "microphone_record" })
        assertEquals(
            "microphone_record",
            PermissionRegistry.spec("microphone_record", sdkInt = 33, minimalMode = false)?.id,
        )
    }
}
