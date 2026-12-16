package com.obot.app.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.net.Uri
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.graphics.drawable.GradientDrawable
import androidx.core.content.ContextCompat
import com.obot.app.R
import com.obot.app.agent.InMemorySecretStore
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.api.OpenApiServiceHost
import com.obot.app.api.PermissionRegistry
import com.obot.app.service.AccessibilitySnapshot
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class PermissionCenterUiTest {

    /** 按平台探针语义复刻特殊分派：all-files 与通知连接态为独立事实通道。 */
    private class FakeProbe(
        private val grantedPermissions: Set<String> = emptySet(),
        private val allFilesGranted: Boolean = false,
        private val listenerConnected: Boolean = false,
    ) : com.obot.app.api.PermissionGrantProbe {
        override fun isPermissionGranted(permission: String): Boolean = when (permission) {
            Manifest.permission.MANAGE_EXTERNAL_STORAGE -> allFilesGranted
            Manifest.permission.BIND_NOTIFICATION_LISTENER_SERVICE -> listenerConnected
            else -> permission in grantedPermissions
        }
    }

    private fun appContext(): Context = RuntimeEnvironment.getApplication()

    private fun allTexts(view: View, out: MutableList<String> = mutableListOf()): List<String> {
        if (view is TextView) out += view.text.toString()
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) allTexts(view.getChildAt(i), out)
        }
        return out
    }

    private fun rowTexts(group: LinearLayout, specId: String): List<String> {
        val row = group.findViewWithTag<View>(PermissionCenterUi.TAG_ROW_PREFIX + specId)
        assertNotNull("缺少权限行 $specId", row)
        return allTexts(row)
    }

    @Test
    fun buildRows_groupsMediaAndLocationIntoSingleRows() {
        val context = appContext()
        val group = LinearLayout(context)
        PermissionCenterUi.buildRows(context, group, FakeProbe())

        // 分组后共 9 行（相册/所有文件/通讯录/短信/相机/定位/拨号/通知/麦克风录音），行与分隔线交替
        assertEquals(9 * 2 - 1, group.childCount)
        val micTexts = rowTexts(group, "microphone_record")
        assertTrue(micTexts.contains("麦克风录音"))
        assertTrue(micTexts.any { it.contains(Manifest.permission.RECORD_AUDIO) })
        val mediaTexts = rowTexts(group, "media_all")
        assertTrue(mediaTexts.contains("相册"))
        // 标准名按当前 SDK 注册表取值（SDK<33 三项映射同一旧常量）
        listOf("media_images", "media_video", "media_audio").forEach { specId ->
            val permission = PermissionRegistry.spec(specId)!!.permissions.single()
            assertTrue("$specId 标准名应展示: $permission", mediaTexts.any { it.contains(permission) })
        }
        val locationTexts = rowTexts(group, "location")
        assertTrue(locationTexts.contains("定位"))
        assertTrue(locationTexts.any { it.contains(Manifest.permission.ACCESS_FINE_LOCATION) })
        assertTrue(locationTexts.any { it.contains(Manifest.permission.ACCESS_COARSE_LOCATION) })
        // 单项行不再存在（媒体/定位已折叠），其余单项行保留且展示标准权限名
        assertEquals(null, group.findViewWithTag<View>(PermissionCenterUi.TAG_ROW_PREFIX + "media_images"))
        assertEquals(null, group.findViewWithTag<View>(PermissionCenterUi.TAG_ROW_PREFIX + "location_fine"))
        // 条目标题不带括号注记（注册表/API 标题不变，仅界面展示剥除尾部括号）
        assertTrue(rowTexts(group, "files_all").contains("所有文件访问"))
        assertTrue(rowTexts(group, "files_all").none { it.contains("（公共目录）") })
        assertTrue(rowTexts(group, "notification_listener").contains("通知内容读取"))
        assertTrue(rowTexts(group, "notification_listener").none { it.contains("（通知使用权）") })
        assertTrue(rowTexts(group, "contacts_read").any { it.contains(Manifest.permission.READ_CONTACTS) })
        assertTrue(rowTexts(group, "camera_capture").any { it.contains(Manifest.permission.CAMERA) })
        assertTrue(rowTexts(group, "call_phone").any { it.contains(Manifest.permission.CALL_PHONE) })
    }

    @Test
    fun mediaGroup_statesSdk32() {
        val context = appContext()
        fun mediaRow(granted: Set<String>): List<String> {
            val group = LinearLayout(context)
            PermissionCenterUi.buildRows(context, group, FakeProbe(grantedPermissions = granted))
            return rowTexts(group, "media_all")
        }

        // SDK<33 图/视/音同映射 READ_EXTERNAL_STORAGE，无法构造部分态（部分态在 SDK34 类验证）
        val allMediaPerms = listOf("media_images", "media_video", "media_audio")
            .flatMap { PermissionRegistry.spec(it)!!.permissions }.toSet()
        assertTrue(mediaRow(allMediaPerms).contains("已授予（完整）"))
        assertTrue(mediaRow(emptySet()).contains("未授予 · 系统弹窗授权"))
    }

    @Test
    fun locationGroup_threeStates() {
        val context = appContext()
        fun locationRow(granted: Set<String>): List<String> {
            val group = LinearLayout(context)
            PermissionCenterUi.buildRows(context, group, FakeProbe(grantedPermissions = granted))
            return rowTexts(group, "location")
        }

        assertTrue(locationRow(setOf(Manifest.permission.ACCESS_FINE_LOCATION)).contains("已授予（精确）"))
        assertTrue(locationRow(setOf(Manifest.permission.ACCESS_COARSE_LOCATION)).contains("已授予（粗略）"))
        assertTrue(locationRow(emptySet()).contains("未授予 · 系统弹窗授权"))
    }

    @Test
    fun compactPartialLocationRow_keepsStatusText() {
        val context = appContext()
        val group = LinearLayout(context)
        PermissionCenterUi.buildRows(
            context,
            group,
            FakeProbe(grantedPermissions = setOf(Manifest.permission.ACCESS_COARSE_LOCATION)),
            compact = true,
        )
        // 部分授予的紧凑行保留状态说明并给升级入口，且不出现「未授予」。
        val locationTexts = rowTexts(group, "location")
        assertTrue(locationTexts.contains("已授予（粗略）"))
        assertTrue(locationTexts.contains("去授权"))
        assertFalse(locationTexts.any { it.contains("未授予") })
        // 未授权紧凑行只剩「去授权」，无状态字样。
        val cameraTexts = rowTexts(group, "camera_capture")
        assertTrue(cameraTexts.contains("去授权"))
        assertFalse(cameraTexts.any { it.contains("未授予") })
    }

    @Test
    fun locationGroupAction_requestsFineLocationOnly() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val group = LinearLayout(activity)
        PermissionCenterUi.buildRows(activity, group, FakeProbe())
        val action = group.findViewWithTag<View>(PermissionCenterUi.TAG_ACTION_PREFIX + "location")
        assertNotNull(action)
        assertTrue(action.performClick())

        val intent = shadowOf(activity).nextStartedActivity
        assertNotNull(intent)
        val permissions = intent.getStringArrayExtra(PermissionRequestActivity.EXTRA_PERMISSIONS)!!.toSet()
        assertEquals(setOf(Manifest.permission.ACCESS_FINE_LOCATION), permissions)
    }

    @Test
    fun statuses_specialSpecsUsePlatformProbes() {
        val context = appContext()
        val probe = FakeProbe(
            grantedPermissions = setOf(Manifest.permission.READ_CONTACTS),
            allFilesGranted = true,
            listenerConnected = true,
        )
        val group = LinearLayout(context)
        PermissionCenterUi.buildRows(context, group, probe)

        // 通讯录：运行时权限授予
        assertTrue(rowTexts(group, "contacts_read").contains("已授予"))
        // 所有文件访问：走 isExternalStorageManager 专用判定（FakeProbe 返回 true）
        assertTrue(rowTexts(group, "files_all").contains("已授予"))
        // 通知使用权：以监听服务连接态判定（与 API 门禁同源）
        assertTrue(rowTexts(group, "notification_listener").contains("已授予"))
        // 未授予项给出去授权入口
        assertTrue(rowTexts(group, "sms_read").contains("去授权"))
        assertTrue(rowTexts(group, "sms_read").contains("未授予 · 系统弹窗授权"))

        val (granted, total) = PermissionCenterUi.grantedCount(context, probe)
        // 按可见行计：通讯录/所有文件/通知三组已授予，共 9 行
        assertEquals(3, granted)
        assertEquals(9, total)
    }

    @Test
    fun deniedRow_actionLaunchesRuntimeRequest() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val spec = PermissionRegistry.spec("contacts_read")!!
        assertTrue(PermissionCenterUi.launchAuth(activity, spec))

        val intent = shadowOf(activity).nextStartedActivity
        assertNotNull(intent)
        assertEquals(PermissionRequestActivity::class.java.name, intent.component?.className)
        val permissions = intent.getStringArrayExtra(PermissionRequestActivity.EXTRA_PERMISSIONS)
        assertTrue(permissions!!.contains(Manifest.permission.READ_CONTACTS))
    }

    @Test
    fun filesRow_actionLaunchesAllFilesSettingsWithPackageUri() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val spec = PermissionRegistry.spec("files_all")!!
        assertTrue(PermissionCenterUi.launchAuth(activity, spec))

        val intent = shadowOf(activity).nextStartedActivity
        assertNotNull(intent)
        assertEquals(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, intent.action)
        assertEquals(Uri.fromParts("package", activity.packageName, null), intent.data)
    }

    @Test
    fun sdkBelow34_hidesPartialMediaSpec() {
        val ids = PermissionRegistry.specs().map { it.id }
        assertFalse(ids.contains("media_partial"))
        val context = appContext()
        val group = LinearLayout(context)
        PermissionCenterUi.buildRows(context, group, FakeProbe())
        assertEquals(
            null,
            group.findViewWithTag<View>(PermissionCenterUi.TAG_ROW_PREFIX + "media_partial"),
        )
        // 相册组行在 SDK<34 不含部分照片标准名
        assertTrue(rowTexts(group, "media_all").none { it.contains(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) })
    }

    @Test
    fun specialSpecs_negativeProbesStayDenied() {
        val context = appContext()
        // 服务未连接、且运行时权限集含 MANAGE_EXTERNAL_STORAGE（误读权限串或误用已启用集合的
        // 实现应判授予，正确的连接态专用判定应仍未授予）：覆盖已启用未绑定窗口负例。
        val probe = FakeProbe(
            grantedPermissions = setOf(Manifest.permission.MANAGE_EXTERNAL_STORAGE),
            allFilesGranted = false,
            listenerConnected = false,
        )
        val group = LinearLayout(context)
        PermissionCenterUi.buildRows(context, group, probe)
        assertTrue(rowTexts(group, "files_all").contains("去授权"))
        assertTrue(rowTexts(group, "notification_listener").contains("去授权"))
    }

    /** 双端同源（t0188）：同一探针事实下 UI 状态与注册表（API 状态视图同源）逐项一致。 */
    @Test
    fun uiStatuses_matchRegistryStatusesPerProbe() {
        val context = appContext()
        val probes = listOf(
            FakeProbe(),
            FakeProbe(
                grantedPermissions = setOf(
                    Manifest.permission.READ_CONTACTS,
                    Manifest.permission.CAMERA,
                ),
                allFilesGranted = true,
                listenerConnected = true,
            ),
            FakeProbe(
                grantedPermissions = setOf(Manifest.permission.MANAGE_EXTERNAL_STORAGE),
                listenerConnected = false,
            ),
        )
        probes.forEach { probe ->
            val ui = PermissionCenterUi.statuses(context, probe)
            val registry = PermissionRegistry.statuses(probe::isPermissionGranted)
            assertEquals(
                registry.map { it.spec.id to it.granted },
                ui.map { it.first.id to it.second },
            )
        }
    }

    @Test
    fun grantedRowAction_isNotClickable() {
        val context = appContext()
        val probe = FakeProbe(grantedPermissions = setOf(Manifest.permission.READ_CONTACTS))
        val group = LinearLayout(context)
        PermissionCenterUi.buildRows(context, group, probe)
        val action = group.findViewWithTag<View>(PermissionCenterUi.TAG_ACTION_PREFIX + "contacts_read")
        assertNotNull(action)
        assertFalse(action.hasOnClickListeners())
        val deniedAction = group.findViewWithTag<View>(PermissionCenterUi.TAG_ACTION_PREFIX + "sms_read")
        assertTrue(deniedAction.hasOnClickListeners())
    }

    @Test
    fun notificationRow_actionLaunchesListenerSettings() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val spec = PermissionRegistry.spec("notification_listener")!!
        assertTrue(PermissionCenterUi.launchAuth(activity, spec))

        val intent = shadowOf(activity).nextStartedActivity
        assertNotNull(intent)
        assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, intent.action)
    }

    @Test
    fun appSettingsAuthType_launchesAppDetails() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val spec = com.obot.app.api.OptionalPermissionSpec(
            id = "synthetic_app_settings",
            title = "合成条目",
            permissions = listOf("com.example.SYNTHETIC"),
            authType = com.obot.app.api.PermissionAuthType.APP_SETTINGS,
            authTarget = "",
            hint = "",
            capability = "synthetic",
        )
        assertTrue(PermissionCenterUi.launchAuth(activity, spec))

        val intent = shadowOf(activity).nextStartedActivity
        assertNotNull(intent)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals(Uri.fromParts("package", activity.packageName, null), intent.data)
    }

    @Test
    fun minimalMode_buildRows_groupsEightRowsWithoutMicrophone() {
        val context = appContext()
        val group = LinearLayout(context)
        val (granted, total) = PermissionCenterUi.buildRows(
            context,
            group,
            FakeProbe(),
            minimalMode = true,
        )
        assertEquals(0, granted)
        assertEquals(8, total)
        assertEquals(8 * 2 - 1, group.childCount)
        assertEquals(null, group.findViewWithTag<View>(PermissionCenterUi.TAG_ROW_PREFIX + "microphone_record"))
        listOf(
            "media_all", "files_all", "contacts_read", "sms_read",
            "camera_capture", "location", "call_phone", "notification_listener",
        ).forEach { rowId ->
            assertNotNull("极简模式缺少权限行 $rowId", group.findViewWithTag<View>(PermissionCenterUi.TAG_ROW_PREFIX + rowId))
        }
        assertTrue(
            PermissionCenterUi.statuses(context, FakeProbe(), minimalMode = true)
                .none { it.first.id == "microphone_record" },
        )
        assertEquals(0 to 8, PermissionCenterUi.grantedCount(context, FakeProbe(), minimalMode = true))
        // 全功能模式默认仍包含麦克风录音共 9 行。
        assertEquals(0 to 9, PermissionCenterUi.grantedCount(context, FakeProbe()))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PermissionCenterPartialMediaUiTest {

    @Test
    fun sdk34_listsPartialMediaSpecRow() {
        val context = RuntimeEnvironment.getApplication()
        val group = LinearLayout(context)
        PermissionCenterUi.buildRows(
            context,
            group,
            object : com.obot.app.api.PermissionGrantProbe {
                override fun isPermissionGranted(permission: String): Boolean = false
            },
        )
        // 部分照片并入相册组行：组行存在且标准名行含部分照片常量
        val row = group.findViewWithTag<View>(PermissionCenterUi.TAG_ROW_PREFIX + "media_all")
        assertNotNull(row)
        assertEquals(null, group.findViewWithTag<View>(PermissionCenterUi.TAG_ROW_PREFIX + "media_partial"))
        val texts = mutableListOf<String>()
        fun collect(view: View) {
            if (view is TextView) texts += view.text.toString()
            if (view is ViewGroup) for (i in 0 until view.childCount) collect(view.getChildAt(i))
        }
        collect(row)
        assertTrue(texts.any { it.contains(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) })
    }

    private fun probeGranting(vararg granted: String): com.obot.app.api.PermissionGrantProbe {
        val grantedSet = granted.toSet()
        return object : com.obot.app.api.PermissionGrantProbe {
            override fun isPermissionGranted(permission: String): Boolean = permission in grantedSet
        }
    }

    private fun rowTextsOf(group: LinearLayout, rowId: String): List<String> {
        val row = group.findViewWithTag<View>(PermissionCenterUi.TAG_ROW_PREFIX + rowId)
        assertNotNull(row)
        val texts = mutableListOf<String>()
        fun collect(view: View) {
            if (view is TextView) texts += view.text.toString()
            if (view is ViewGroup) for (i in 0 until view.childCount) collect(view.getChildAt(i))
        }
        collect(row)
        return texts
    }

    @Test
    fun sdk34_compactPartialMediaRow_showsStatusAndUpgradeAction() {
        val context = RuntimeEnvironment.getApplication()
        val group = LinearLayout(context)
        // 仅图片授予：相册组为部分授予，紧凑行须同时保留状态与「去授权」升级入口。
        PermissionCenterUi.buildRows(
            context,
            group,
            probeGranting(Manifest.permission.READ_MEDIA_IMAGES),
            compact = true,
        )
        val texts = rowTextsOf(group, "media_all")
        assertTrue(texts.contains("部分授予"))
        assertTrue(texts.contains("去授权"))
        assertFalse(texts.any { it.contains("未授予") })
    }

    @Test
    fun sdk34_mediaGroup_threeStates() {
        val context = RuntimeEnvironment.getApplication()
        fun mediaRow(vararg granted: String): List<String> {
            val group = LinearLayout(context)
            PermissionCenterUi.buildRows(context, group, probeGranting(*granted))
            return rowTextsOf(group, "media_all")
        }

        assertTrue(
            mediaRow(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_AUDIO,
            ).contains("已授予（完整）")
        )
        assertTrue(mediaRow(Manifest.permission.READ_MEDIA_IMAGES).contains("部分授予"))
        assertTrue(
            mediaRow(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED).contains("部分授予")
        )
        assertTrue(mediaRow().contains("未授予 · 系统弹窗授权"))
    }

    /** 汇总按组计（t0189 AC-0005）：相册部分授予、定位仅粗略均计入已授予组。 */
    @Test
    fun sdk34_grantedCount_countsPartialGroups() {
        val context = RuntimeEnvironment.getApplication()
        assertEquals(
            1 to 9,
            PermissionCenterUi.grantedCount(context, probeGranting(Manifest.permission.READ_MEDIA_IMAGES)),
        )
        assertEquals(
            1 to 9,
            PermissionCenterUi.grantedCount(context, probeGranting(Manifest.permission.ACCESS_COARSE_LOCATION)),
        )
        assertEquals(0 to 9, PermissionCenterUi.grantedCount(context, probeGranting()))
    }

    @Test
    fun sdk34_mediaGroupAction_requestsMissingUnionWithPartialPairing() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val group = LinearLayout(activity)
        PermissionCenterUi.buildRows(
            activity,
            group,
            probeGranting(Manifest.permission.READ_MEDIA_IMAGES),
        )
        val action = group.findViewWithTag<View>(PermissionCenterUi.TAG_ACTION_PREFIX + "media_all")
        assertNotNull(action)
        assertTrue(action.performClick())

        val intent = shadowOf(activity).nextStartedActivity
        assertNotNull(intent)
        assertEquals(PermissionRequestActivity::class.java.name, intent.component?.className)
        val permissions = intent.getStringArrayExtra(PermissionRequestActivity.EXTRA_PERMISSIONS)!!.toSet()
        // 部分照片条目未授予，其配对请求含图片（平台重选语义）；视频/音频为缺项
        assertEquals(
            setOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_AUDIO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            ),
            permissions,
        )
    }
}

/** 页面级接线（t0187 review Round 1）：两界面真装配权限行，授权变化经 onResume 刷新。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class PermissionCenterWiringUiTest {

    private val secrets = InMemorySecretStore()

    @After
    fun tearDown() {
        BridgeHomeActivity.clearTestOverrides()
        AgentSettingsActivity.secretStoreFactory = null
        StandaloneAgentHost.resetForTest()
        OpenApiServiceHost.resetForTest()
    }

    private fun textsOf(view: View, out: MutableList<String> = mutableListOf()): List<String> {
        if (view is TextView) out += view.text.toString()
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) textsOf(view.getChildAt(i), out)
        }
        return out
    }

    private fun rowTexts(root: View, specId: String): List<String> {
        val row = root.findViewWithTag<View>(PermissionCenterUi.TAG_ROW_PREFIX + specId)
        assertNotNull("缺少权限行 $specId", row)
        return textsOf(row)
    }

    @Test
    fun bridgeHomeCard_rendersRowsAndRefreshesOnResume() {
        BridgeHomeActivity.secretStoreFactory = { secrets }
        BridgeHomeActivity.accessibilitySnapshotProvider = {
            AccessibilitySnapshot(
                serviceBound = true,
                enabledServices = "com.obot.app/.service.ObotAccessibilityService",
                hasWriteSecureSettings = true,
                notificationsEnabled = true,
            )
        }
        StandaloneAgentHost.resetForTest()
        val controller = Robolectric.buildActivity(BridgeHomeActivity::class.java).setup()
        val activity = controller.get()
        val group = activity.findViewById<LinearLayout>(R.id.llBridgePermissions)
        assertTrue(group.childCount > 0)
        assertTrue(rowTexts(group, "contacts_read").contains("去授权"))
        assertFalse(rowTexts(group, "contacts_read").any { it.contains("未授予") })

        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.READ_CONTACTS)
        controller.resume()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertTrue(rowTexts(group, "contacts_read").contains("已授予"))
    }

    @Test
    fun settingsGroup_rendersRowsAndRefreshesOnResume() {
        AgentSettingsActivity.secretStoreFactory = { secrets }
        val controller = Robolectric.buildActivity(AgentSettingsActivity::class.java).setup()
        val activity = controller.get()
        val group = activity.findViewById<LinearLayout>(R.id.llGroupPermissions)
        assertTrue(group.childCount > 0)
        assertTrue(rowTexts(group, "sms_read").contains("去授权"))

        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.READ_SMS)
        controller.resume()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertTrue(rowTexts(group, "sms_read").contains("已授予"))
    }
}

/** 视觉资源锚点（t0187 AC-0001）：深色顶栏色与分组圆角下限。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class PermissionResourcesUiTest {

    @Test
    fun headerColor_isDarkInk() {
        val context = RuntimeEnvironment.getApplication()
        assertEquals(0xFF0D2233.toInt(), ContextCompat.getColor(context, R.color.app_header))
        assertEquals(0xFF0D2233.toInt(), ContextCompat.getColor(context, R.color.app_input_bar))
    }

    @Test
    fun insetGroupCornerRadius_atLeast16dp() {
        val context = RuntimeEnvironment.getApplication()
        val drawable = ContextCompat.getDrawable(context, R.drawable.bg_inset_group) as GradientDrawable
        val radiusPx = drawable.cornerRadius
        assertNotNull(radiusPx)
        val minPx = 16 * context.resources.displayMetrics.density
        assertTrue("分组圆角应 ≥16dp，实际 ${radiusPx / context.resources.displayMetrics.density}dp", radiusPx >= minPx)
    }
}

/** 单一探针平台分派（t0188）：特殊权限不得走 checkSelfPermission 捷径。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class PermissionGrantProbeTest {

    @After
    fun resetChecker() {
        StandaloneAgentHost.resetForTest()
    }

    @Test
    fun notificationPermission_delegatesToServiceConnectionState() {
        val probe = com.obot.app.api.AndroidPermissionGrantProbe(RuntimeEnvironment.getApplication())
        val permission = Manifest.permission.BIND_NOTIFICATION_LISTENER_SERVICE
        assertEquals(
            com.obot.app.service.ObotNotificationListenerService.isConnected(),
            probe.isPermissionGranted(permission),
        )
        // 连接态正例：常量 false 或 checkSelfPermission 捷径在此翻红
        val controller = Robolectric.buildService(
            com.obot.app.service.ObotNotificationListenerService::class.java,
        ).create()
        try {
            controller.get().onListenerConnected()
            assertTrue(probe.isPermissionGranted(permission))
            controller.get().onListenerDisconnected()
            assertFalse(probe.isPermissionGranted(permission))
        } finally {
            runCatching { controller.get().onListenerDisconnected() }
            controller.destroy()
        }
    }

    @Test
    fun manageExternalStorage_delegatesToHostCheckerDynamically() {
        val probe = com.obot.app.api.AndroidPermissionGrantProbe(RuntimeEnvironment.getApplication())
        StandaloneAgentHost.externalStorageManagerChecker = { true }
        assertTrue(probe.isPermissionGranted(Manifest.permission.MANAGE_EXTERNAL_STORAGE))
        StandaloneAgentHost.externalStorageManagerChecker = { false }
        assertFalse(probe.isPermissionGranted(Manifest.permission.MANAGE_EXTERNAL_STORAGE))
    }
}
