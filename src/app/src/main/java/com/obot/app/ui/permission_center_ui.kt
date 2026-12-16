package com.obot.app.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.obot.app.R
import com.obot.app.api.AndroidPermissionGrantProbe
import com.obot.app.api.OptionalPermissionSpec
import com.obot.app.api.PermissionAuthType
import com.obot.app.api.PermissionGrantProbe
import com.obot.app.api.PermissionRegistry

/**
 * 权限中心行构建器（t0187）：设置页「权限与能力」分区与极简面板权限卡共用同一条目源
 * （[PermissionRegistry]）、同一授予判定与同一授权拉起，不维护第二份权限逻辑。
 *
 * t0189 UI 分组层：注册表条目不变，仅展示层合并——媒体四条目合成为「相册」一行
 * （一次申请图/视/音，状态完整/部分/未授予）、定位两条目合成为「定位」一行
 * （精确/粗略任一授予即满足能力）；其余条目各一行。每行展示所含标准权限常量名。
 */
internal object PermissionCenterUi {

    const val ID_FILES_ALL = "files_all"
    const val TAG_ROW_PREFIX = "perm_row_"
    const val TAG_ACTION_PREFIX = "perm_action_"

    /**
     * 授予判定与 API 同源（t0188）：全部条目走注册表同一谓词 + 同一探针实现
     * （[AndroidPermissionGrantProbe]），UI 不再自备特殊条目分支；
     * 通知使用权以服务连接态为准，与通知列表门禁一致。
     */
    fun isGranted(
        context: Context,
        spec: OptionalPermissionSpec,
        probe: PermissionGrantProbe = AndroidPermissionGrantProbe(context),
    ): Boolean = PermissionRegistry.isGranted(spec) { probe.isPermissionGranted(it) }

    fun statuses(
        context: Context,
        probe: PermissionGrantProbe = AndroidPermissionGrantProbe(context),
        minimalMode: Boolean = false,
    ): List<Pair<OptionalPermissionSpec, Boolean>> =
        PermissionRegistry.specs(minimalMode = minimalMode).map { spec -> spec to isGranted(context, spec, probe) }

    /** 按可见行计：合并组任一授予即计入（相册部分授予、定位粗略均计已授予组）。 */
    fun grantedCount(
        context: Context,
        probe: PermissionGrantProbe = AndroidPermissionGrantProbe(context),
        minimalMode: Boolean = false,
    ): Pair<Int, Int> {
        val grantedById = statuses(context, probe, minimalMode).associate { it.first.id to it.second }
        val groups = groups(PermissionRegistry.specs(minimalMode = minimalMode))
        return groups.count { groupState(it, grantedById).state != GroupState.DENIED } to groups.size
    }

    /** 返回按行计（已授予组数， 总行数），与行内判定同一次探针结果，保证汇总与逐行一致。 */
    fun buildRows(
        context: Context,
        group: LinearLayout,
        probe: PermissionGrantProbe = AndroidPermissionGrantProbe(context),
        compact: Boolean = false,
        minimalMode: Boolean = false,
    ): Pair<Int, Int> {
        group.removeAllViews()
        val grantedById = statuses(context, probe, minimalMode).associate { it.first.id to it.second }
        val groups = groups(PermissionRegistry.specs(minimalMode = minimalMode))
        groups.forEachIndexed { index, permissionGroup ->
            group.addView(buildGroupRow(context, permissionGroup, grantedById, compact))
            if (index < groups.lastIndex) {
                group.addView(View(context).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        dp(context, 1),
                    ).apply { marginStart = dp(context, 15) }
                    setBackgroundColor(ContextCompat.getColor(context, R.color.app_divider))
                })
            }
        }
        return groups.count { groupState(it, grantedById).state != GroupState.DENIED } to groups.size
    }

    /** 界面标题去掉注册表尾部括号注记（如「所有文件访问（公共目录）」→「所有文件访问」），API 标题不变。 */
    private fun displayTitle(spec: OptionalPermissionSpec): String =
        spec.title.replace(Regex("\\s*（[^）]*）\\s*$"), "")

    private enum class GroupState { GRANTED, PARTIAL, DENIED }

    private data class PermissionGroup(
        val id: String,
        val title: String,
        val specs: List<OptionalPermissionSpec>,
    )

    private val MEDIA_CORE_IDS = listOf("media_images", "media_video", "media_audio")
    private val MEDIA_GROUP_IDS = MEDIA_CORE_IDS + "media_partial"
    private val LOCATION_GROUP_IDS = listOf("location_fine", "location_coarse")

    /** 分组只折叠媒体与定位，保序出现在首个成员位置；其余条目各成一行。 */
    private fun groups(specs: List<OptionalPermissionSpec>): List<PermissionGroup> {
        val byId = specs.associateBy { it.id }
        val result = mutableListOf<PermissionGroup>()
        var mediaAdded = false
        var locationAdded = false
        for (spec in specs) {
            when (spec.id) {
                in MEDIA_GROUP_IDS -> if (!mediaAdded) {
                    result += PermissionGroup(
                        "media_all",
                        "相册",
                        MEDIA_GROUP_IDS.mapNotNull(byId::get),
                    )
                    mediaAdded = true
                }

                in LOCATION_GROUP_IDS -> if (!locationAdded) {
                    result += PermissionGroup(
                        "location",
                        "定位",
                        LOCATION_GROUP_IDS.mapNotNull(byId::get),
                    )
                    locationAdded = true
                }

                else -> result += PermissionGroup(spec.id, displayTitle(spec), listOf(spec))
            }
        }
        return result
    }

    private data class GroupViewState(
        val state: GroupState,
        val statusText: String,
        val showAction: Boolean,
    )

    private fun groupState(
        group: PermissionGroup,
        grantedById: Map<String, Boolean>,
    ): GroupViewState = when (group.id) {
        "media_all" -> {
            val coreGranted = MEDIA_CORE_IDS.count { grantedById[it] == true }
            val anyGranted = group.specs.any { grantedById[it.id] == true }
            when {
                coreGranted == MEDIA_CORE_IDS.size ->
                    GroupViewState(GroupState.GRANTED, "已授予（完整）", showAction = false)

                anyGranted ->
                    GroupViewState(GroupState.PARTIAL, "部分授予", showAction = true)

                else ->
                    GroupViewState(GroupState.DENIED, "未授予 · ${authLabel(group.specs.first())}", showAction = true)
            }
        }

        "location" -> when {
            grantedById["location_fine"] == true ->
                GroupViewState(GroupState.GRANTED, "已授予（精确）", showAction = false)

            grantedById["location_coarse"] == true ->
                GroupViewState(GroupState.PARTIAL, "已授予（粗略）", showAction = false)

            else ->
                GroupViewState(GroupState.DENIED, "未授予 · ${authLabel(group.specs.first())}", showAction = true)
        }

        else -> {
            val spec = group.specs.single()
            if (grantedById[spec.id] == true) {
                GroupViewState(GroupState.GRANTED, "已授予", showAction = false)
            } else {
                GroupViewState(GroupState.DENIED, "未授予 · ${authLabel(spec)}", showAction = true)
            }
        }
    }

    private fun buildGroupRow(
        context: Context,
        permissionGroup: PermissionGroup,
        grantedById: Map<String, Boolean>,
        compact: Boolean,
    ): LinearLayout {
        val viewState = groupState(permissionGroup, grantedById)
        val row = LinearLayout(context).apply {
            tag = TAG_ROW_PREFIX + permissionGroup.id
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(context, 52)
            setPadding(dp(context, 15), dp(context, 10), dp(context, 12), dp(context, 10))
        }
        val labels = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        labels.addView(
            TextView(context).apply {
                text = permissionGroup.title
                textSize = 14.5f
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            }
        )
        if (compact) {
            row.minimumHeight = dp(context, 48)
            row.addView(labels)
            // 紧凑行：未授权只留「去授权」；部分授予保留状态并给升级入口（定位仅粗略亦然）；已授予只显示状态。
            val compactShowAction = viewState.showAction ||
                (permissionGroup.id == "location" && viewState.state == GroupState.PARTIAL)
            if (!viewState.showAction || viewState.state == GroupState.PARTIAL) {
                row.addView(TextView(context).apply {
                    tag = TAG_ACTION_PREFIX + permissionGroup.id
                    text = viewState.statusText.substringBefore(" · ")
                    textSize = 13f
                    setTextColor(ContextCompat.getColor(context, if (viewState.showAction) R.color.brand_primary else R.color.esp_online_fg))
                })
            }
            if (compactShowAction) {
                row.addView(TextView(context).apply {
                    text = "去授权"
                    textSize = 13f
                    setPaddingRelative(dp(context, 8), 0, 0, 0)
                    setTextColor(ContextCompat.getColor(context, R.color.brand_primary))
                    setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_chevron_right, 0)
                })
                row.setOnClickListener { launchGroupAuth(context, permissionGroup, grantedById) }
            }
            return row
        }
        labels.addView(
            TextView(context).apply {
                text = viewState.statusText
                textSize = 11.5f
                setTextColor(
                    ContextCompat.getColor(
                        context,
                        when (viewState.state) {
                            GroupState.GRANTED -> R.color.esp_online_fg
                            GroupState.PARTIAL -> R.color.status_warn_fg
                            GroupState.DENIED -> R.color.text_muted
                        },
                    )
                )
            }
        )
        labels.addView(
            TextView(context).apply {
                text = permissionGroup.specs.flatMap { it.permissions }.distinct()
                    .joinToString(" · ")
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            }
        )
        row.addView(labels)
        if (viewState.showAction) {
            row.addView(
                TextView(context).apply {
                    tag = TAG_ACTION_PREFIX + permissionGroup.id
                    text = "去授权"
                    textSize = 12.5f
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    setTextColor(ContextCompat.getColor(context, R.color.brand_primary))
                    setPadding(dp(context, 12), dp(context, 10), dp(context, 4), dp(context, 10))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { launchGroupAuth(context, permissionGroup, grantedById) }
                }
            )
        } else {
            row.addView(
                TextView(context).apply {
                    tag = TAG_ACTION_PREFIX + permissionGroup.id
                    text = "已授予"
                    textSize = 12.5f
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    setTextColor(ContextCompat.getColor(context, R.color.brand_primary))
                    setPadding(dp(context, 12), dp(context, 6), dp(context, 2), dp(context, 6))
                }
            )
        }
        return row
    }

    /** 合并行拉起：相册一次请求未授予项全集；定位只请求精细（弹窗可改选粗略）。 */
    private fun launchGroupAuth(
        context: Context,
        permissionGroup: PermissionGroup,
        grantedById: Map<String, Boolean>,
    ): Boolean = when (permissionGroup.id) {
        "media_all" -> {
            val missing = permissionGroup.specs.filter { grantedById[it.id] != true }
            val permissions = missing
                .flatMap { PermissionRegistry.launchPermissions(it, android.os.Build.VERSION.SDK_INT) }
                .distinct()
            PermissionRequestActivity.request(context, permissions)
        }

        "location" -> PermissionRequestActivity.request(
            context,
            listOf(Manifest.permission.ACCESS_FINE_LOCATION),
        )

        else -> launchAuth(context, permissionGroup.specs.single())
    }

    private fun authLabel(spec: OptionalPermissionSpec): String = when (spec.authType) {
        PermissionAuthType.RUNTIME_DIALOG -> "系统弹窗授权"
        PermissionAuthType.SPECIAL_SETTINGS -> "系统设置页授权"
        PermissionAuthType.APP_SETTINGS -> "应用设置页授权"
    }

    /** 与 API 侧同一拉起分流：运行时弹窗走透明承载页，特殊设置跳系统页。 */
    fun launchAuth(context: Context, spec: OptionalPermissionSpec): Boolean = when (spec.authType) {
        PermissionAuthType.RUNTIME_DIALOG ->
            PermissionRequestActivity.request(
                context,
                PermissionRegistry.launchPermissions(spec, android.os.Build.VERSION.SDK_INT),
            )

        PermissionAuthType.SPECIAL_SETTINGS -> runCatching {
            val intent = Intent(spec.authTarget)
            if (spec.id == ID_FILES_ALL) {
                intent.data = Uri.fromParts("package", context.packageName, null)
            }
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)

        PermissionAuthType.APP_SETTINGS -> runCatching {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.fromParts("package", context.packageName, null))
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
