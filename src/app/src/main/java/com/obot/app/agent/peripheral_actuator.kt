package com.obot.app.agent

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.accessibilityservice.AccessibilityService
import com.obot.app.bridge.BleHidClient
import com.obot.app.bridge.HidLinkException
import com.obot.app.bridge.HidMode
import com.obot.app.executor.ActionUnsupportedException
import com.obot.app.executor.ExecutorAborted
import com.obot.app.executor.PointerExecutor
import com.obot.app.input.AccessibilityImeTextCommitter
import com.obot.app.input.AccessibilityKeypadLocator
import com.obot.app.input.AccessibilityNodeFieldInspector
import com.obot.app.input.AccessibilityNodeTextWriter
import com.obot.app.input.AccessibilityPasteMenuLocator
import com.obot.app.input.AccessibilitySubmitActionLocator
import com.obot.app.input.AndroidClipboardWriter
import com.obot.app.input.InputRoute
import com.obot.app.input.MouseMenuClipboardPaster
import com.obot.app.input.NormalizedPoint
import com.obot.app.input.PointerExecutorTapper
import com.obot.app.input.TextInputException
import com.obot.app.input.TextInputOptions
import com.obot.app.input.TextInputRouter
import com.obot.app.input.TextInputTarget
import com.obot.app.service.ObotAccessibilityService

internal val VALID_PACKAGE_NAME = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

internal object InstalledAppResolver {
    private val ALIASES: Map<String, List<String>> = mapOf(
        "美团" to listOf("com.sankuai.meituan", "com.sankuai.meituan.takeoutnew"),
        "美团外卖" to listOf("com.sankuai.meituan.takeoutnew", "com.sankuai.meituan"),
        "com.meituan.android" to listOf("com.sankuai.meituan", "com.sankuai.meituan.takeoutnew"),
        "com.meituan" to listOf("com.sankuai.meituan"),
        "大众点评" to listOf("com.dianping.v1"),
        "点评" to listOf("com.dianping.v1"),
        "com.dianping" to listOf("com.dianping.v1"),
        "饿了么" to listOf("me.ele"),
        "com.eleme" to listOf("me.ele"),
        "me.ele.android" to listOf("me.ele"),
        "微信" to listOf("com.tencent.mm"),
        "wechat" to listOf("com.tencent.mm"),
        "企业微信" to listOf("com.tencent.wework"),
        "qq" to listOf("com.tencent.mobileqq"),
        "淘宝" to listOf("com.taobao.taobao"),
        "手机淘宝" to listOf("com.taobao.taobao"),
        "闲鱼" to listOf("com.taobao.idlefish"),
        "com.xianyu.app" to listOf("com.taobao.idlefish"),
        "飞猪" to listOf("com.taobao.trip"),
        "飞猪旅行" to listOf("com.taobao.trip"),
        "支付宝" to listOf("com.eg.android.AlipayGphone"),
        "com.alipay.android" to listOf("com.eg.android.AlipayGphone"),
        "京东" to listOf("com.jingdong.app.mall"),
        "com.jd.app" to listOf("com.jingdong.app.mall"),
        "拼多多" to listOf("com.xunmeng.pinduoduo"),
        "com.pinduoduo" to listOf("com.xunmeng.pinduoduo"),
        "小红书" to listOf("com.xingin.xhs"),
        "com.xiaohongshu.app" to listOf("com.xingin.xhs"),
        "com.xiaohongshu" to listOf("com.xingin.xhs"),
        "抖音" to listOf("com.ss.android.ugc.aweme"),
        "com.douyin.app" to listOf("com.ss.android.ugc.aweme"),
        "com.bytedance.douyin" to listOf("com.ss.android.ugc.aweme"),
        "哔哩哔哩" to listOf("tv.danmaku.bili", "com.bilibili.app.in"),
        "b站" to listOf("tv.danmaku.bili", "com.bilibili.app.in"),
        "bilibili" to listOf("tv.danmaku.bili", "com.bilibili.app.in"),
        "com.bilibili.app" to listOf("tv.danmaku.bili"),
        "高德地图" to listOf("com.autonavi.minimap"),
        "高德" to listOf("com.autonavi.minimap"),
        "com.amap.android" to listOf("com.autonavi.minimap"),
        "百度地图" to listOf("com.baidu.BaiduMap"),
        "滴滴" to listOf("com.sdu.didi.psnger"),
        "滴滴出行" to listOf("com.sdu.didi.psnger"),
        "设置" to listOf("com.android.settings"),
        "系统设置" to listOf("com.android.settings"),
    )

    fun resolvePackage(context: Context, rawTarget: String): String? {
        val clean = rawTarget.trim()
        if (clean.isEmpty()) return null
        val pm = context.packageManager
        val key = clean.lowercase()
        if (VALID_PACKAGE_NAME.matches(clean)) {
            if (pm.getLaunchIntentForPackage(clean) != null) return clean
            ALIASES[key]?.firstOrNull { candidate -> pm.getLaunchIntentForPackage(candidate) != null }?.let { return it }
            // 标准包名格式未安装时沿用已知别名，但严禁拆词/子串匹配到无关应用（t0231）。
            return null
        }
        ALIASES[key]?.firstOrNull { candidate -> pm.getLaunchIntentForPackage(candidate) != null }?.let { return it }
        val installed = queryLaunchableApps(context)
        return resolveCandidatePackage(clean, installed)
    }

    internal fun resolveCandidatePackage(
        rawTarget: String,
        installedApps: List<Pair<String, String>>,
    ): String? {
        val clean = rawTarget.trim()
        if (clean.isEmpty()) return null
        val key = clean.lowercase()
        val installedPkgs = installedApps.map { it.first }.toSet()
        ALIASES[key]?.firstOrNull { it in installedPkgs }?.let { return it }
        installedApps.firstOrNull { (pkg, _) -> pkg.equals(clean, ignoreCase = true) }?.let { return it.first }
        if (VALID_PACKAGE_NAME.matches(clean)) return null
        installedApps.firstOrNull { (_, label) -> label.equals(clean, ignoreCase = true) }?.let { return it.first }
        if (clean.contains(':')) return null
        if (clean.length >= 2) {
            val labelMatches = installedApps.filter { (_, label) ->
                label.isNotBlank() &&
                    (label.contains(clean, ignoreCase = true) || clean.contains(label, ignoreCase = true))
            }
            // 仅保留唯一命中的受控应用名匹配，避免宽泛子串误拉无关应用（t0231）。
            if (labelMatches.size == 1) return labelMatches.single().first
        }
        return null
    }

    fun summarizeInstalledApps(context: Context, maxCount: Int = 200): String {
        val apps = queryLaunchableApps(context)
            .filter { (pkg, _) -> pkg != AgentPackages.SELF_APP }
            .distinctBy { it.first }
            .take(maxCount)
        if (apps.isEmpty()) return ""
        return apps.joinToString("、") { (pkg, label) ->
            if (label.isNotBlank()) "$label($pkg)" else pkg
        }
    }

    fun listInstalledAppsFormatted(context: Context, query: String = ""): String {
        val q = query.trim()
        val apps = queryLaunchableApps(context)
            .filter { (pkg, _) -> pkg != AgentPackages.SELF_APP }
            .distinctBy { it.first }
        val filtered = if (q.isEmpty()) {
            apps
        } else {
            val aliasCandidates = ALIASES[q.lowercase()].orEmpty().toSet()
            apps.filter { (pkg, label) ->
                pkg in aliasCandidates ||
                    label.contains(q, ignoreCase = true) ||
                    pkg.contains(q, ignoreCase = true)
            }
        }
        if (filtered.isEmpty()) {
            return if (q.isEmpty()) "未读取到本机已安装应用" else "本机未找到名称或包名包含「$q」的已安装应用"
        }
        return filtered.joinToString("\n") { (pkg, label) ->
            if (label.isNotBlank()) "- $label：$pkg" else "- $pkg"
        }
    }

    /**
     * 可启动应用结构化列表（名称 + 包名），供开放 API `GET /v1/apps` 复用；
     * 与 `listInstalledAppsFormatted` 共享同一过滤语义，包名围栏由调用方按作用域模式追加。
     */
    fun listInstalledApps(context: Context, query: String = ""): List<Pair<String, String>> {
        val q = query.trim()
        val apps = queryLaunchableApps(context)
            .filter { (pkg, _) -> pkg != AgentPackages.SELF_APP }
            .distinctBy { it.first }
        if (q.isEmpty()) return apps
        val aliasCandidates = ALIASES[q.lowercase()].orEmpty().toSet()
        return apps.filter { (pkg, label) ->
            pkg in aliasCandidates ||
                label.contains(q, ignoreCase = true) ||
                pkg.contains(q, ignoreCase = true)
        }
    }

    fun resolveAppLabel(context: Context, packageName: String): String {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return ""
        return runCatching {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(appInfo).toString().trim().ifBlank { pkg }
        }.getOrDefault(pkg)
    }

    private fun queryLaunchableApps(context: Context): List<Pair<String, String>> = runCatching {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val resolved = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        resolved.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val label = info.loadLabel(pm).toString().trim()
            pkg to label
        }.distinctBy { it.first }
    }.getOrDefault(emptyList())
}

internal fun buildStandaloneTextRouter(
    context: Context,
    executor: PointerExecutor,
    riskGuardEnabledProvider: () -> Boolean = { true },
): TextInputRouter {
    val tapper = PointerExecutorTapper(executor)
    val serviceProvider = { ObotAccessibilityService.instance }
    val nodeWriter = AccessibilityNodeTextWriter(serviceProvider = serviceProvider)
    val imeCommitter = AccessibilityImeTextCommitter(serviceProvider = serviceProvider)
    val passwordFieldsAllowed = { !riskGuardEnabledProvider() }
    val fieldInspector = AccessibilityNodeFieldInspector(
        serviceProvider = serviceProvider,
        passwordFieldsAllowed = passwordFieldsAllowed,
    )
    val clipboardPaster = MouseMenuClipboardPaster(
        clipboardWriter = AndroidClipboardWriter(context),
        pointer = tapper,
        pasteMenuLocator = AccessibilityPasteMenuLocator(serviceProvider = serviceProvider),
        inputAnchorProvider = { nodeWriter.focusedInputCenter() },
        fieldClearer = { fieldInspector.clearFocusedField() },
    )
    return TextInputRouter(
        pointer = tapper,
        nodeWriter = nodeWriter,
        imeCommitter = imeCommitter,
        clipboardPaster = clipboardPaster,
        keypadLocator = AccessibilityKeypadLocator(serviceProvider = serviceProvider),
        submitLocator = AccessibilitySubmitActionLocator(serviceProvider = serviceProvider),
        fieldInspector = fieldInspector,
        passwordFieldsAllowed = passwordFieldsAllowed,
    )
}

/** 媒体流音量步进实现：调节后回读 (before, after, max)；无服务返回 null。 */
internal fun stepMediaVolume(context: Context?, up: Boolean): Triple<Int, Int, Int>? {
    val manager = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
    val before = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
    manager.adjustStreamVolume(
        AudioManager.STREAM_MUSIC,
        if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
        0,
    )
    val after = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
    val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    return Triple(before, after, max)
}

/** 开放 API 原子观察结果：@编号控件树文本与可选截图原文。 */
internal data class HostObservation(
    val ok: Boolean = false,
    val error: String = "",
    val foregroundPackage: String = "",
    val locked: Boolean = false,
    val secureFrame: Boolean = false,
    val passwordField: Boolean = false,
    val elementsText: String = "",
    val elementCount: Int = 0,
    val screenshotBase64: String? = null,
    val screenshotError: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    /** 当屏结构树内容签名；动作端点据此判定旧 `@编号` 是否已失效。 */
    val contentSignature: String = "",
)

/** 外设连接与板载唤醒词状态快照，供设置页与主界面观察。 */
internal data class PeripheralStatusSnapshot(
    val connected: Boolean = false,
    val linkSummary: String = "外设未连接",
    val mode: HidMode = HidMode.UNKNOWN,
    val hidReady: Boolean = false,
    val bleHidReady: Boolean = false,
    val wakeWords: List<String> = emptyList(),
    val activeWakeWord: String = "",
    val wakeCatalogError: String? = null,
    val micState: com.obot.app.bridge.HidMicState = com.obot.app.bridge.HidMicState.UNKNOWN,
    val lastError: String? = null,
    val blePaired: Boolean? = null,
    val pairingWindowOpen: Boolean? = null,
    val pairingWindowRemainingSec: Int? = null,
    val fwVersion: String = "",
    /** 外设上报板型画像（generic_4m/voice_16m）；未上报时为空串。 */
    val boardProfile: String = "",
    val otaSlot: String = "",
    val otaState: String = "",
    val otaRollbackDetected: Boolean = false,
    val otaLastInvalidSlot: String? = null,
    val transport: com.obot.app.bridge.ControlTransport = com.obot.app.bridge.ControlTransport.NONE,
    /** 已连外设的主体地址与广播名，供 mDNS/health 报告外设标识；未连为空。 */
    val deviceAddress: String = "",
    val deviceName: String = "",
    /** 板子出厂唯一硬件 ID（obot-XXXXXX，蓝牙/USB 同源）；未知为空。 */
    val boardId: String = "",
    /** 当前 BLE 连接实测信号强度（dBm）；USB 或未测得时为空。 */
    val rssiDbm: Int? = null,
)

/**
 * 已绑板板号解析（统一口径）：快照板号优先；无板号时在已绑候选中先按
 * 快照设备名/地址命中当前板，命中不了回退首个候选，无候选为空。
 * 候选板号取 obot-* 广播名，无名时由其 MAC 派生。
 */
internal fun resolveBondedBoardId(
    snapshot: PeripheralStatusSnapshot,
    candidates: List<android.bluetooth.BluetoothDevice>,
): String {
    if (snapshot.boardId.isNotBlank()) return snapshot.boardId
    val matched = candidates.firstOrNull { dev ->
        (snapshot.deviceName.isNotBlank() && dev.name == snapshot.deviceName) ||
            (snapshot.deviceAddress.isNotBlank() &&
                dev.address.equals(snapshot.deviceAddress, ignoreCase = true))
    } ?: candidates.firstOrNull()
    val device = matched ?: return ""
    return device.name?.takeIf { it.startsWith("obot-") }
        ?: deriveBoardIdFromMac(device.address.orEmpty())
}

/** 由蓝牙 MAC 派生板号（与固件 deriveBleName 同规则：全 MAC 的 FNV-1a 64 位哈希映射 62 字符表取 8 位）。 */
internal fun deriveBoardIdFromMac(mac: String): String {
    val hex = mac.filter { it.isDigit() || it.lowercaseChar() in 'a'..'f' }.uppercase()
    if (hex.length != 12) return ""
    val bytes = (0 until 6).map { hex.substring(it * 2, it * 2 + 2).toInt(16) }
    if (bytes.all { it == 0 }) return "obot-00000000"
    var hash = 14695981039346656037uL
    for (byte in bytes) {
        hash = hash xor byte.toULong()
        hash *= 1099511628211uL
    }
    val alphabet = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    val out = StringBuilder("obot-")
    repeat(8) {
        out.append(alphabet[(hash % 62uL).toInt()])
        hash /= 62uL
    }
    return out.toString()
}

/** 端侧任务执行器：将 LocalAgentRuntime 动作绑定到纯鼠标 PointerExecutor、免键盘 TextInputRouter 与全局急停。 */
internal class PeripheralActuator(
    private val clientProvider: () -> BleHidClient?,
    private val pointerProvider: () -> PointerExecutor?,
    private val textRouterProvider: () -> TextInputRouter?,
    private val launcher: (String) -> LaunchOutcome,
    private val stop: HardStopController,
    /** 系统全局动作执行位（recents/notifications/power）；默认走本应用无障碍服务，单测可注入假实现。 */
    private val globalActionPerformer: ((Int) -> Boolean)? = null,
    /** 系统媒体音量步进位：入参 true=调高，返回 (before, after, max)；null=音量服务不可用。 */
    private val volumeStepper: ((Boolean) -> Triple<Int, Int, Int>?)? = null,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val uiSignatureProvider: (() -> String?)? = null,
) : Actuator {
    override fun execute(action: AgentAction): ExecutionResult {
        if (stop.isStopped()) {
            return ExecutionResult(
                ok = false,
                reason = "已停止",
                error = ActionError(ActionErrorCode.EXECUTION_ABORTED, "已停止", retryable = false),
            )
        }
        return try {
            dispatchAction(action)
        } catch (e: ActionUnsupportedException) {
            val msg = e.message ?: "动作不支持"
            ExecutionResult(
                ok = false,
                reason = msg,
                error = ActionError(
                    code = ActionErrorCode.ACTION_UNSUPPORTED,
                    message = msg,
                    hint = "请确认外设处于绝对触控路径（USB_ABS/BLE_ABS）并已升级至内置固件",
                    retryable = false,
                ),
            )
        } catch (e: ExecutorAborted) {
            val msg = e.message ?: "外设执行中止"
            ExecutionResult(
                ok = false,
                reason = msg,
                error = ActionError(ActionErrorCode.EXECUTION_ABORTED, msg, retryable = false),
            )
        } catch (e: TextInputException) {
            val msg = e.message ?: "文字输入失败"
            ExecutionResult(
                ok = false,
                reason = msg,
                textCommitted = false,
                error = ActionError(
                    code = e.errorCode,
                    message = msg,
                    hint = if (e.errorCode == ActionErrorCode.PASSWORD_FIELD_RESTRICTED) {
                        "密码框受保护，请交由用户本人手动输入"
                    } else {
                        "请核对目标输入框是否聚焦，或请求用户手动输入"
                    },
                    retryable = e.errorCode != ActionErrorCode.PASSWORD_FIELD_RESTRICTED,
                ),
            )
        } catch (e: HidLinkException) {
            val msg = e.message ?: "外设通信失败"
            ExecutionResult(
                ok = false,
                reason = msg,
                error = ActionError(ActionErrorCode.PERIPHERAL_DISCONNECTED, msg, retryable = false),
            )
        } catch (e: Exception) {
            val msg = e.message ?: "执行异常"
            ExecutionResult(
                ok = false,
                reason = msg,
                error = ActionError(ActionErrorCode.EXECUTION_FAILED, msg, retryable = false),
            )
        }
    }

    override fun releaseAll() {
        runCatching { clientProvider()?.emergencyStop() }
    }

    private fun dispatchAction(action: AgentAction): ExecutionResult = when (action) {
        is AgentAction.Tap -> runPointer { it.tap(action.x, action.y) }
        is AgentAction.LongPress -> runPointer { it.longPress(action.x, action.y, action.durationMs) }
        is AgentAction.Swipe -> runPointer {
            it.swipe(action.x1, action.y1, action.x2, action.y2, action.durationMs)
        }
        is AgentAction.Pinch -> runPointer {
            it.pinch(action.x, action.y, action.directionIn, action.magnitude)
        }
        is AgentAction.DoubleTap -> runPointer {
            it.doubleTap(action.x, action.y, action.intervalMs)
        }
        is AgentAction.Drag -> runPointer {
            it.drag(action.x1, action.y1, action.x2, action.y2, action.holdMs, action.durationMs)
        }
        is AgentAction.Type -> handleType(action)
        is AgentAction.Key -> handleKey(action.combo)
        is AgentAction.Launch -> when (val outcome = launcher(action.packageName)) {
            is LaunchOutcome.Launched -> {
                settlePostLaunchWindow()
                ExecutionResult(
                    ok = true,
                    reason = "已进入目标应用：${outcome.foregroundPackage}",
                    foregroundPackage = outcome.foregroundPackage,
                )
            }
            is LaunchOutcome.Blocked -> ExecutionResult(
                ok = false,
                reason = outcome.reason,
                error = ActionError(
                    code = ActionErrorCode.RISK_BLOCKED,
                    message = outcome.reason,
                    retryable = false,
                ),
            )
            is LaunchOutcome.Failed -> ExecutionResult(
                ok = false,
                reason = outcome.reason,
                foregroundPackage = outcome.foregroundPackage.orEmpty(),
                error = ActionError(
                    code = ActionErrorCode.LAUNCH_FAILED,
                    message = outcome.reason,
                    hint = "请核对本机已安装应用包名与当前前台，或调用 list_apps 查询，若确实未安装请用 finish 告知用户",
                    retryable = true,
                ),
            )
            LaunchOutcome.Aborted -> ExecutionResult(
                ok = false,
                reason = "已停止",
                error = ActionError(ActionErrorCode.EXECUTION_ABORTED, "已停止", retryable = false),
            )
        }
        is AgentAction.Wait -> {
            waitAdaptively(action.ms.toLong())
            if (stop.isStopped()) {
                ExecutionResult(
                    ok = false,
                    reason = "已停止",
                    error = ActionError(ActionErrorCode.EXECUTION_ABORTED, "已停止", retryable = false),
                )
            } else {
                ExecutionResult(true, "")
            }
        }
        AgentAction.Back -> runClient { it.send("back") }
        AgentAction.Home -> runClient { it.send("homescreen") }
        is AgentAction.Finish, is AgentAction.ListApps, AgentAction.ReadScreen, AgentAction.RequestImage, is AgentAction.Remember ->
            ExecutionResult(true)
        is AgentAction.TapElement -> {
            val x = action.fallbackX
            val y = action.fallbackY
            if (x != null && y != null) {
                runPointer { it.tap(x, y) }
            } else {
                val msg = "未找到控件「${action.target}」且无回退坐标"
                ExecutionResult(
                    ok = false,
                    reason = msg,
                    error = ActionError(
                        code = ActionErrorCode.TARGET_NOT_FOUND,
                        message = msg,
                        hint = "请核对当屏 @编号 或先滑动查找目标",
                        retryable = true,
                    ),
                )
            }
        }
    }

    private fun handleType(action: AgentAction.Type): ExecutionResult {
        val router = textRouterProvider() ?: return ExecutionResult(
            ok = false,
            reason = "文字输入路由未就绪",
            textCommitted = false,
            error = ActionError(ActionErrorCode.TEXT_INPUT_FAILED, "文字输入路由未就绪", retryable = false),
        )
        val target = if (action.resolvedTargetX != null && action.resolvedTargetY != null) {
            TextInputTarget(point = NormalizedPoint(action.resolvedTargetX!!, action.resolvedTargetY!!), ensureFocusTap = true)
        } else {
            TextInputTarget()
        }
        val receipt = router.dispatchWithReceipt(
            text = action.text,
            target = target,
            options = TextInputOptions(clearFirst = action.clearFirst, submit = action.submit),
        )
        val committed = receipt.countsAsCommitted() && (receipt.route != InputRoute.EMPTY || action.clearFirst)
        return ExecutionResult(
            ok = true,
            reason = receipt.formatHonestSummary(action.text),
            textCommitted = committed,
            textReceipt = receipt,
        )
    }

    private fun handleKey(combo: String): ExecutionResult = when (combo.trim().lowercase()) {
        "back" -> runClient { it.send("back") }
        "home", "homescreen" -> runClient { it.send("homescreen") }
        "enter", "return", "search", "send", "done", "go" -> runText { it.submit() }
        // 系统全局动作走本应用无障碍服务（非手势注入，不以 canPerformGestures 为前提）。
        "recents" -> runGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS, combo)
        "notifications" -> runGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, combo)
        "power" -> runGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN, combo)
        "volume_up" -> adjustVolume(up = true)
        "volume_down" -> adjustVolume(up = false)
        else -> ExecutionResult(
            ok = false,
            reason = "纯鼠标外设不支持实体按键组合：$combo",
            error = ActionError(ActionErrorCode.UNKNOWN_ACTION, "纯鼠标外设不支持实体按键组合：$combo", retryable = true),
        )
    }

    private fun runGlobalAction(action: Int, combo: String): ExecutionResult {
        val performer = globalActionPerformer
            ?: { actionId -> ObotAccessibilityService.instance?.performGlobalAction(actionId) ?: false }
        val accepted = runCatching { performer(action) }.getOrDefault(false)
        return if (accepted) {
            ExecutionResult(true)
        } else {
            val msg = "系统全局动作未被接受：$combo（无障碍服务未启用或系统拒绝）"
            ExecutionResult(
                ok = false,
                reason = msg,
                error = ActionError(
                    code = ActionErrorCode.EXECUTION_FAILED,
                    message = msg,
                    hint = "请确认本应用无障碍服务已启用",
                    retryable = true,
                ),
            )
        }
    }

    /** 媒体流音量步进并回读真实变化；已达上限/下限时如实回报未变化。 */
    private fun adjustVolume(up: Boolean): ExecutionResult {
        val stepped = volumeStepper?.invoke(up) ?: return ExecutionResult(
            ok = false,
            reason = "系统音量服务不可用",
            error = ActionError(
                code = ActionErrorCode.EXECUTION_FAILED,
                message = "系统音量服务不可用",
                retryable = false,
            ),
        )
        val (before, after, max) = stepped
        if (after == before) {
            val edge = if (up) "已达上限" else "已达下限"
            val msg = "媒体流音量未变化：$before->$after（上限 $max，$edge）"
            return ExecutionResult(
                ok = false,
                reason = msg,
                error = ActionError(
                    code = ActionErrorCode.EXECUTION_FAILED,
                    message = msg,
                    retryable = false,
                ),
            )
        }
        return ExecutionResult(true, "媒体流音量 $before->$after（上限 $max）")
    }

    private inline fun runPointer(block: (PointerExecutor) -> Unit): ExecutionResult {
        val pointer = pointerProvider() ?: return ExecutionResult(
            ok = false,
            reason = "外设未连接，无法执行指针操作",
            error = ActionError(ActionErrorCode.PERIPHERAL_DISCONNECTED, "外设未连接，无法执行指针操作", retryable = false),
        )
        block(pointer)
        return ExecutionResult(true)
    }

    private inline fun runClient(block: (BleHidClient) -> Unit): ExecutionResult {
        val client = clientProvider() ?: return ExecutionResult(
            ok = false,
            reason = "外设未连接，无法发送指令",
            error = ActionError(ActionErrorCode.PERIPHERAL_DISCONNECTED, "外设未连接，无法发送指令", retryable = false),
        )
        block(client)
        return ExecutionResult(true)
    }

    private inline fun runText(block: (TextInputRouter) -> Any?): ExecutionResult {
        val router = textRouterProvider() ?: return ExecutionResult(
            ok = false,
            reason = "文字输入路由未就绪",
            error = ActionError(ActionErrorCode.TEXT_INPUT_FAILED, "文字输入路由未就绪", retryable = false),
        )
        block(router)
        return ExecutionResult(true)
    }

    private fun settlePostLaunchWindow() {
        if (uiSignatureProvider == null || stop.isStopped()) return
        waitAdaptively(LAUNCH_TRANSITION_TIMEOUT_MS)
        if (!stop.isStopped()) {
            sleeper(LAUNCH_ANIMATION_SETTLE_MS)
        }
    }

    private fun waitAdaptively(ms: Long) {
        val budget = ms.coerceAtLeast(0L)
        if (budget == 0L || stop.isStopped()) return
        val initialSignature = uiSignatureProvider?.invoke()
        val startMs = clockMs()
        var slept = 0L
        while (!stop.isStopped()) {
            val elapsed = maxOf(slept, clockMs() - startMs)
            val remaining = budget - elapsed
            if (remaining <= 0L) break
            val chunk = minOf(remaining, WAIT_SLICE_MS)
            sleeper(chunk)
            slept += chunk
            if (stop.isStopped()) break
            val currentSignature = uiSignatureProvider?.invoke()
            if (initialSignature != null && currentSignature != null && currentSignature != initialSignature) {
                break
            }
        }
    }

    private companion object {
        const val WAIT_SLICE_MS = 100L
        const val LAUNCH_TRANSITION_TIMEOUT_MS = 800L
        const val LAUNCH_ANIMATION_SETTLE_MS = 150L
    }
}
