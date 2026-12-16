package com.obot.app.api

import android.Manifest
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/** 可选权限的拉起方式（t0180 方案 A）：用户同意后由手机端拉起对应授权面。 */
internal enum class PermissionAuthType(val wireName: String) {
    RUNTIME_DIALOG("runtime_dialog"),
    SPECIAL_SETTINGS("special_settings"),
    APP_SETTINGS("app_settings"),
}

/**
 * 一个可选权限条目：`id` 面向 API（状态查询与缺权响应共用），
 * `permissions` 为该条目覆盖的系统权限（媒体组随 SDK 版本映射）。
 * 后续批次（t0183/t0184）只向 [PermissionRegistry] 注册新条目即可接入统一闭环。
 */
internal data class OptionalPermissionSpec(
    val id: String,
    val title: String,
    val permissions: List<String>,
    val authType: PermissionAuthType,
    val authTarget: String,
    val hint: String,
    val capability: String,
    /** 仅全功能模式适用（极简模式隐藏且 API 不暴露/不拉起）。 */
    val fullModeOnly: Boolean = false,
)

internal data class OptionalPermissionStatus(
    val spec: OptionalPermissionSpec,
    val granted: Boolean,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", spec.id)
        .put("title", spec.title)
        .put("granted", granted)
        .put("permissions", JSONArray(spec.permissions))
        .put("auth_type", spec.authType.wireName)
        .put("auth_target", spec.authTarget)
        .put("hint", spec.hint)
        .put("capability", spec.capability)
}

/** 媒体读取权限映射与可见范围判定（纯函数，checker 注入便于单测）。 */
internal object MediaPermissions {
    fun imagesPermission(sdkInt: Int): String =
        if (sdkInt >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE

    fun videoPermission(sdkInt: Int): String =
        if (sdkInt >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE

    fun audioPermission(sdkInt: Int): String =
        if (sdkInt >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE

    val partialPermission: String = Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED

    fun hasAnyMediaPermission(granted: (String) -> Boolean, sdkInt: Int): Boolean =
        granted(imagesPermission(sdkInt)) ||
            granted(videoPermission(sdkInt)) ||
            granted(audioPermission(sdkInt)) ||
            partialGranted(granted, sdkInt)

    fun partialGranted(granted: (String) -> Boolean, sdkInt: Int): Boolean =
        sdkInt >= 34 && granted(partialPermission)

    /**
     * 可见范围：无任何媒体权限返回 null（列表入口应回缺权结构）；
     * 图/视/音全授予为 all_visible，仅部分授予（含部分照片授权）为 partial_visible。
     */
    fun scope(granted: (String) -> Boolean, sdkInt: Int): String? {
        if (!hasAnyMediaPermission(granted, sdkInt)) return null
        val all = granted(imagesPermission(sdkInt)) &&
            granted(videoPermission(sdkInt)) &&
            granted(audioPermission(sdkInt))
        return if (all) "all_visible" else "partial_visible"
    }

    fun permissionIdForMime(mime: String): String = when {
        mime.startsWith("audio/") -> "media_audio"
        mime.startsWith("video/") -> "media_video"
        else -> "media_images"
    }

    /** 本应用写入项恒可读；其余按 mime 类型权限读（图片含部分照片授权）判定。 */
    fun canRead(
        granted: (String) -> Boolean,
        sdkInt: Int,
        selfWritten: Boolean,
        mime: String,
    ): Boolean {
        if (selfWritten) return true
        val permission = when {
            mime.startsWith("audio/") -> audioPermission(sdkInt)
            mime.startsWith("video/") -> videoPermission(sdkInt)
            else -> imagesPermission(sdkInt)
        }
        if (granted(permission)) return true
        return mime.startsWith("image/") && partialGranted(granted, sdkInt)
    }
}

/** 可选权限注册表（媒体组 + t0183/t0184 批次 + t0197 麦克风录音）。 */
internal object PermissionRegistry {
    fun specs(
        sdkInt: Int = Build.VERSION.SDK_INT,
        minimalMode: Boolean = false,
    ): List<OptionalPermissionSpec> =
        (mediaSpecs(sdkInt) + filesContactsSmsSpecs() + listOf(microphoneSpec()))
            .filter { !minimalMode || !it.fullModeOnly }

    /** t0197：麦克风录音纳入统一权限中心；手机麦路径缺权走统一 403，外设板载麦不受影响。 */
    private fun microphoneSpec() = OptionalPermissionSpec(
        id = "microphone_record",
        title = "麦克风录音",
        permissions = listOf(Manifest.permission.RECORD_AUDIO),
        authType = PermissionAuthType.RUNTIME_DIALOG,
        authTarget = Manifest.permission.RECORD_AUDIO,
        hint = "未授予麦克风录音权限，无法使用手机麦收音；请确认后通过按需授权拉起系统弹窗授予（外设板载麦不受影响）。",
        capability = "voice_listen_phone_mic",
        fullModeOnly = true,
    )

    /** t0183 批次条目：所有文件访问走特殊设置页，通讯录/短信走运行时弹窗。 */
    private fun filesContactsSmsSpecs(): List<OptionalPermissionSpec> = listOf(
        OptionalPermissionSpec(
            id = "files_all",
            title = "所有文件访问（公共存储）",
            permissions = listOf(Manifest.permission.MANAGE_EXTERNAL_STORAGE),
            authType = PermissionAuthType.SPECIAL_SETTINGS,
            authTarget = android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            hint = "未授予所有文件访问权限，无法读写公共存储目录或删除自有公共文件；请确认后通过按需授权跳转所有文件访问页授予。",
            capability = "files_public",
        ),
        OptionalPermissionSpec(
            id = "contacts_read",
            title = "通讯录读取",
            permissions = listOf(Manifest.permission.READ_CONTACTS),
            authType = PermissionAuthType.RUNTIME_DIALOG,
            authTarget = Manifest.permission.READ_CONTACTS,
            hint = "未授予通讯录读取权限，无法查询联系人；请确认后通过按需授权拉起系统弹窗授予。",
            capability = "contacts_list",
        ),
        OptionalPermissionSpec(
            id = "sms_read",
            title = "短信读取",
            permissions = listOf(Manifest.permission.READ_SMS),
            authType = PermissionAuthType.RUNTIME_DIALOG,
            authTarget = Manifest.permission.READ_SMS,
            hint = "未授予短信读取权限，无法查询短信；请确认后通过按需授权拉起系统弹窗授予。",
            capability = "sms_list",
        ),
        OptionalPermissionSpec(
            id = "camera_capture",
            title = "相机拍照",
            permissions = listOf(Manifest.permission.CAMERA),
            authType = PermissionAuthType.RUNTIME_DIALOG,
            authTarget = Manifest.permission.CAMERA,
            hint = "未授予相机权限，无法程序化拍照；请确认后通过按需授权拉起系统弹窗授予。",
            capability = "camera_capture",
        ),
        OptionalPermissionSpec(
            id = "location_fine",
            title = "精确定位",
            permissions = listOf(Manifest.permission.ACCESS_FINE_LOCATION),
            authType = PermissionAuthType.RUNTIME_DIALOG,
            authTarget = Manifest.permission.ACCESS_FINE_LOCATION,
            hint = "未授予定位权限，无法获取当前位置；请确认后通过按需授权拉起系统弹窗授予（粗略定位亦可）。",
            capability = "location_get",
        ),
        OptionalPermissionSpec(
            id = "location_coarse",
            title = "粗略定位",
            permissions = listOf(Manifest.permission.ACCESS_COARSE_LOCATION),
            authType = PermissionAuthType.RUNTIME_DIALOG,
            authTarget = Manifest.permission.ACCESS_COARSE_LOCATION,
            hint = "未授予粗略定位权限，无法获取当前位置；请确认后通过按需授权拉起系统弹窗授予。",
            capability = "location_get",
        ),
        OptionalPermissionSpec(
            id = "call_phone",
            title = "直接拨号",
            permissions = listOf(Manifest.permission.CALL_PHONE),
            authType = PermissionAuthType.RUNTIME_DIALOG,
            authTarget = Manifest.permission.CALL_PHONE,
            hint = "未授予拨号权限，无法直接拨号；请确认后通过按需授权拉起系统弹窗授予，或改走界面拨号盘。",
            capability = "dialer_call",
        ),
        OptionalPermissionSpec(
            id = "notification_listener",
            title = "通知内容读取（通知使用权）",
            permissions = listOf(Manifest.permission.BIND_NOTIFICATION_LISTENER_SERVICE),
            authType = PermissionAuthType.SPECIAL_SETTINGS,
            authTarget = android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
            hint = "未开启通知使用权，无法读取近期通知；请确认后通过按需授权跳转通知使用权设置页授予「欧宝通知读取」。",
            capability = "notification_list",
        ),
    )

    private fun mediaSpecs(sdkInt: Int): List<OptionalPermissionSpec> = listOf(
        OptionalPermissionSpec(
            id = "media_images",
            title = "相册图片读取",
            permissions = listOf(MediaPermissions.imagesPermission(sdkInt)),
            authType = PermissionAuthType.RUNTIME_DIALOG,
            authTarget = MediaPermissions.imagesPermission(sdkInt),
            hint = "未授予相册图片读取权限，无法列出或下载相册图片；请确认后通过按需授权拉起系统弹窗授予。",
            capability = "media_list",
        ),
        OptionalPermissionSpec(
            id = "media_video",
            title = "相册视频读取",
            permissions = listOf(MediaPermissions.videoPermission(sdkInt)),
            authType = PermissionAuthType.RUNTIME_DIALOG,
            authTarget = MediaPermissions.videoPermission(sdkInt),
            hint = "未授予相册视频读取权限，无法列出或下载相册视频；请确认后通过按需授权拉起系统弹窗授予。",
            capability = "media_list",
        ),
        OptionalPermissionSpec(
            id = "media_audio",
            title = "相册音频读取",
            permissions = listOf(MediaPermissions.audioPermission(sdkInt)),
            authType = PermissionAuthType.RUNTIME_DIALOG,
            authTarget = MediaPermissions.audioPermission(sdkInt),
            hint = "未授予相册音频读取权限，无法列出或下载相册音频；请确认后通过按需授权拉起系统弹窗授予。",
            capability = "media_list",
        ),
    ) + if (sdkInt >= 34) {
        // 部分照片授权自 Android 14 起存在；更低版本不注册该条目。
        listOf(
            OptionalPermissionSpec(
                id = "media_partial",
                title = "相册部分照片访问",
                permissions = listOf(MediaPermissions.partialPermission),
                authType = PermissionAuthType.RUNTIME_DIALOG,
                authTarget = MediaPermissions.partialPermission,
                hint = "未授予部分照片访问权限，仅能读取完整授权范围内的照片；请确认后通过按需授权拉起系统弹窗授予。",
                capability = "media_list",
            ),
        )
    } else {
        emptyList()
    }

    /**
     * 拉起请求实际申请的权限集：部分照片条目须与图片权限配对重选
     * （平台在单次请求中提供完整/部分选择），其余条目即其覆盖权限。
     */
    fun launchPermissions(spec: OptionalPermissionSpec, sdkInt: Int): List<String> =
        if (spec.id == "media_partial") {
            listOf(MediaPermissions.imagesPermission(sdkInt), MediaPermissions.partialPermission).distinct()
        } else {
            spec.permissions
        }

    fun spec(
        id: String,
        sdkInt: Int = Build.VERSION.SDK_INT,
        minimalMode: Boolean = false,
    ): OptionalPermissionSpec? =
        specs(sdkInt, minimalMode).firstOrNull { it.id == id }

    fun isGranted(spec: OptionalPermissionSpec, granted: (String) -> Boolean): Boolean =
        spec.permissions.isNotEmpty() && spec.permissions.all(granted)

    fun statuses(
        granted: (String) -> Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT,
        minimalMode: Boolean = false,
    ): List<OptionalPermissionStatus> =
        specs(sdkInt, minimalMode).map { OptionalPermissionStatus(it, isGranted(it, granted)) }

    /** 统一缺权响应体：能力不执行、不以空列表/404 伪装，调用方据此先问用户再拉起授权。 */
    fun missingJson(spec: OptionalPermissionSpec): JSONObject = JSONObject()
        .put("ok", false)
        .put("error_code", "PERMISSION_REQUIRED")
        .put("error", spec.hint)
        .put("permission", spec.id)
        .put("capability", spec.capability)
        .put("granted", false)
        .put("hint", spec.hint)
        .put("auth_type", spec.authType.wireName)
        .put("auth_target", spec.authTarget)
}
