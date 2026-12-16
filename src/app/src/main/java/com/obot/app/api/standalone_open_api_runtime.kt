package com.obot.app.api

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.util.Base64
import com.obot.app.agent.AgentAction
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.AgentPackages
import com.obot.app.agent.AgentScopeMode
import com.obot.app.agent.ElementTargetResolver
import com.obot.app.agent.ExecutionResult
import com.obot.app.agent.InstalledAppResolver
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.RuntimeLogReader
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.agent.TargetResolution
import com.obot.app.agent.VlmMultimodalProbe
import com.obot.app.agent.VlmProbeOutcome
import com.obot.app.agent.VlmProfile
import com.obot.app.agent.LaunchUriPolicy
import com.obot.app.agent.UriTargetResolution
import com.obot.app.agent.launchResolvedUri
import com.obot.app.bridge.BundledFirmwareComparator
import com.obot.app.bridge.FirmwareUpdateAvailability
import com.obot.app.executor.BlePointerPolicy
import com.obot.app.executor.SharedPrefsBlePointerPreferenceStore
import com.obot.app.input.AndroidClipboardReader
import com.obot.app.input.ClipboardFocusReadResult
import com.obot.app.input.ClipboardFocusReader
import com.obot.app.input.readClipboardPlainText
import com.obot.app.input.sensitivePlainClip
import com.obot.app.service.AccessibilityUiObserver
import com.obot.app.service.ObotAccessibilityService
import com.obot.app.service.CaptureShotResult
import com.obot.app.ui.AndroidTtsHealthProbe
import com.obot.app.ui.CheckupReport
import com.obot.app.ui.ReadinessCollector
import com.obot.app.ui.ReadinessDiagnostics
import com.obot.app.ui.ThemeMode
import com.obot.app.ui.ThemePreferences
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/** 生产实现：把开放 API 路由接到端侧宿主、加密存储与外设执行边界。 */
internal class StandaloneOpenApiRuntime(
    private val context: Context,
    private val store: LocalAgentStore,
) : OpenApiRuntime {
    /** 授予判定单源（t0188）：与权限中心 UI 共用同一探针实现。 */
    private val permissionGrantProbe = AndroidPermissionGrantProbe(context)

    /** 剪贴板读取接线测试接缝（t0230）：自身前台判定、锁屏前置判定与聚焦读取器。 */
    @Volatile internal var clipboardForegroundProbe: (Context) -> Boolean = ::defaultClipboardSelfForeground
    @Volatile internal var clipboardLockedProbe: (Context) -> Boolean = ::defaultClipboardLocked
    @Volatile internal var clipboardFocusReaderFactory: (Context) -> ClipboardFocusReader = { ctx ->
        AndroidClipboardReader(ctx)
    }

    override fun isExecutionBusy(): Boolean = StandaloneAgentHost.isExecutionBusy()

    override fun startTask(goal: String, onFinished: (ApiTaskResult) -> Unit): Boolean =
        StandaloneAgentHost.startGoalForApi(
            context = context,
            goal = goal,
            store = store,
            onFinished = { onFinished(it.toApiResult()) },
        )

    override fun submitFollowUp(answer: String, onFinished: (ApiTaskResult) -> Unit): Boolean =
        StandaloneAgentHost.submitFollowUpForApi(
            context = context,
            answer = answer,
            store = store,
            onFinished = { onFinished(it.toApiResult()) },
        )

    override fun wasIrreversibleConfirmationExpired(): Boolean =
        StandaloneAgentHost.wasIrreversibleConfirmationExpired()

    override fun stopAll(): Long = StandaloneAgentHost.hardStop()

    override fun observation(includeScreenshot: Boolean): JSONObject {
        val observation = StandaloneAgentHost.captureObservation(
            includeScreenshot = includeScreenshot,
            allowProtectedFields = !store.loadConfig().riskGuardEnabled,
        )
        if (!observation.ok) {
            return JSONObject()
                .put("ok", false)
                .put("status", 503)
                .put("error", observation.error)
        }
        return JSONObject()
            .put("ok", true)
            .put("foreground_package", observation.foregroundPackage)
            .put("locked", observation.locked)
            .put("secure_frame", observation.secureFrame)
            .put("password_field", observation.passwordField)
            .put("elements", observation.elementsText)
            .put("element_count", observation.elementCount)
            .put("screenshot_base64", observation.screenshotBase64 ?: JSONObject.NULL)
            .put("screenshot_error", observation.screenshotError ?: JSONObject.NULL)
            .put("width", observation.width)
            .put("height", observation.height)
            .put("content_signature", observation.contentSignature)
    }

    override fun execute(action: AgentAction): ExecutionResult =
        StandaloneAgentHost.executeAtomicAction(action, store.loadConfig().riskGuardEnabled)

    override fun executeBatchStep(action: AgentAction, resetStop: Boolean): ExecutionResult =
        StandaloneAgentHost.executeAtomicAction(
            action,
            store.loadConfig().riskGuardEnabled,
            resetStop = resetStop,
        )

    /**
     * 板号统一解析：快照板号优先；冷启/断开无板号时回退已绑板候选
     * （obot-* 名优先，无名时由其 MAC 派生），三端点与 mDNS 同源。
     */
    private fun resolvedBoardId(
        snapshot: com.obot.app.agent.PeripheralStatusSnapshot,
    ): String {
        if (snapshot.boardId.isNotBlank()) return snapshot.boardId
        val candidates = runCatching {
            com.obot.app.bridge.BleDeviceDiscovery(context).bondedCandidates()
        }.getOrDefault(emptyList())
        return com.obot.app.agent.resolveBondedBoardId(snapshot, candidates)
    }

    override fun peripheralJson(): JSONObject {
        val snap = StandaloneAgentHost.peripheralState.value
        val ota = StandaloneAgentHost.otaState.value
        val bundledManifest = ota.bundledManifests[snap.boardProfile]
        val comparison = BundledFirmwareComparator.compare(snap.fwVersion, bundledManifest, snap.boardProfile)
        return JSONObject()
            .put("connected", snap.connected)
            .put("link_summary", snap.linkSummary)
            .put("mode", snap.mode.name.lowercase())
            .put("hid_ready", snap.hidReady)
            .put("ble_hid_ready", snap.bleHidReady)
            .put("transport", snap.transport.name.lowercase())
            .put("active_wake_word", snap.activeWakeWord)
            .put("wake_words", JSONArray(snap.wakeWords))
            .put("ble_paired", snap.blePaired ?: JSONObject.NULL)
            .put("pairing_window_open", snap.pairingWindowOpen ?: JSONObject.NULL)
            .put("pairing_window_remaining_sec", snap.pairingWindowRemainingSec ?: JSONObject.NULL)
            .put("firmware_version", snap.fwVersion)
            .put("ota_slot", snap.otaSlot)
            .put("ota_state", snap.otaState)
            .put("bundled_firmware_version", bundledManifest?.version ?: JSONObject.NULL)
            .put("bundled_firmware_sha256", bundledManifest?.sha256 ?: JSONObject.NULL)
            .put("board_profile", snap.boardProfile.ifBlank { JSONObject.NULL })
            .put("bundled_firmware_error", ota.bundledError ?: JSONObject.NULL)
            .put("firmware_update_available", comparison.availability == FirmwareUpdateAvailability.UPDATE_AVAILABLE)
            .put("firmware_update_status", comparison.availability.name.lowercase())
            .put("ota_active", ota.active)
            .put("ota_progress_percent", ota.progressPercent)
            .put("last_error", snap.lastError ?: JSONObject.NULL)
            .put("wake_catalog_error", snap.wakeCatalogError ?: JSONObject.NULL)
            .put("board_id", resolvedBoardId(snap))
    }

    override fun upgradePeripheralFirmware(): Boolean =
        StandaloneAgentHost.startBundledOtaUpgrade(context)

    override fun connectPeripheral(): Boolean {
        val snapshot = StandaloneAgentHost.connectPeripheral(context)
        return snapshot.connected
    }

    override fun disconnectPeripheral(): Boolean {
        StandaloneAgentHost.disconnectPeripheral()
        return true
    }

    override fun unpairPeripheral(): Boolean = StandaloneAgentHost.unpairPeripheral()

    override fun wakeWordsJson(): JSONObject {
        val snap = StandaloneAgentHost.peripheralState.value
        return JSONObject()
            .put("active_wake_word", snap.activeWakeWord)
            .put("wake_words", JSONArray(snap.wakeWords))
            .put("error", snap.wakeCatalogError ?: JSONObject.NULL)
    }

    override fun selectWakeWord(wordId: String): Boolean = StandaloneAgentHost.selectWakeWord(wordId)

    override fun speak(text: String): Boolean = StandaloneAgentHost.speakText(context, text, store)

    override fun triggerListen(): Boolean =
        StandaloneAgentHost.triggerManualVoiceListen(context, store)

    override fun historyJson(): JSONArray {
        val records = runCatching { store.loadRecords() }.getOrDefault(emptyList())
        return JSONArray().apply {
            records.take(MAX_HISTORY).forEach { record ->
                put(
                    JSONObject()
                        .put("id", record.id)
                        .put("goal", record.goal)
                        .put("status", record.status)
                        .put("reply", record.reply)
                        .put("steps", record.steps)
                        .put("created_at_ms", record.createdAtMs)
                        .put("notes", JSONArray(record.notes))
                        .put("note_progress", record.noteProgress ?: JSONObject.NULL)
                        .put("source", record.source)
                        .put("wake_word", record.wakeWord)
                        .put("blocked_reason", record.blockedReason),
                )
            }
        }
    }

    override fun clearHistory() = StandaloneAgentHost.clearTaskHistory(store)

    override fun currentConfig(): AgentConfig = store.deviceConfig()

    override fun saveConfig(config: AgentConfig): Boolean = runCatching {
        store.saveConfig(config)
        true
    }.getOrDefault(false)

    override fun updateConfig(transform: (AgentConfig) -> AgentConfig?): AgentConfig? =
        runCatching { store.updateConfig(transform) }.getOrNull()

    override fun deviceJson(): JSONObject {
        val config = store.deviceConfig()
        val peripheral = StandaloneAgentHost.peripheralState.value
        val metrics = context.resources.displayMetrics
        val battery = batteryStatus()
        return JSONObject()
            .put(OpenApiController.DEVICE_ID, config.deviceId)
            .put(OpenApiController.DEVICE_NAME, config.deviceName)
            .put(OpenApiController.DEVICE_EDITION, OpenApiController.EDITION_STANDALONE)
            .put("minimal_mode", config.minimalMode)
            .put("board_id", resolvedBoardId(peripheral))
            .put("peripheral_link", peripheralLinkOf(peripheral))
            .put("model", deviceModel())
            .put("android_version", Build.VERSION.RELEASE ?: JSONObject.NULL)
            .put("screen_width", metrics.widthPixels)
            .put("screen_height", metrics.heightPixels)
            .put("battery_percent", battery.first ?: JSONObject.NULL)
            .put("charging", battery.second ?: JSONObject.NULL)
    }

    private fun deviceModel(): String =
        listOf(Build.MANUFACTURER.orEmpty().trim(), Build.MODEL.orEmpty().trim())
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .ifBlank { "unknown" }

    /** 电量与充电状态：系统不提供时返回 null，绝不伪造 0。 */
    private fun batteryStatus(): Pair<Int?, Boolean?> {
        val manager = runCatching {
            context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        }.getOrNull() ?: return null to null
        val percent = runCatching { manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) }
            .getOrNull()
            ?.takeIf { it in 0..100 }
        val charging = runCatching { manager.isCharging }.getOrNull()
        return percent to charging
    }

    override fun saveDeviceIdentity(transform: (AgentConfig) -> AgentConfig?): AgentConfig? = runCatching {
        // 字段增量在存储锁内与最新快照合并，避免并发 PATCH 互相回滚。
        store.updateConfig(transform)?.also { OpenApiServiceHost.refreshDiscovery(store) }
    }.getOrNull()

    override fun probeVlm(profile: VlmProfile): VlmProbeOutcome =
        VlmMultimodalProbe().probe(profile)

    override fun runtimeLogReader(): RuntimeLogReader =
        StandaloneAgentHost.runtimeLogReader(context, store)

    override fun uploadMedia(
        input: java.io.InputStream,
        declaredBytes: Long,
        contentType: String?,
        fileName: String?,
    ): ApiMediaUploadResult =
        com.obot.app.device.DeviceCapabilityService.uploadMedia(context, input, declaredBytes, contentType, fileName)

    override fun listMedia(limit: Int): ApiMediaListResult =
        com.obot.app.device.DeviceCapabilityService.listMedia(context, limit)

    override fun downloadMedia(mediaId: Long): ApiMediaDownloadResult =
        com.obot.app.device.DeviceCapabilityService.downloadMedia(context, mediaId)

    /** 授予态判定委托单一探针（特殊分派理由见 [AndroidPermissionGrantProbe]）。 */
    private fun permissionGranted(permission: String): Boolean =
        permissionGrantProbe.isPermissionGranted(permission)

    override fun permissionStatusJson(): JSONObject {
        val items = JSONArray()
        val minimalMode = store.loadConfig().minimalMode
        PermissionRegistry.statuses(::permissionGranted, minimalMode = minimalMode).forEach { items.put(it.toJson()) }
        return JSONObject().put("ok", true).put("permissions", items)
    }

    override fun requestOptionalPermission(permissionId: String): ApiPermissionRequestOutcome {
        val minimalMode = store.loadConfig().minimalMode
        val spec = PermissionRegistry.spec(permissionId, minimalMode = minimalMode)
            ?: return if (minimalMode && PermissionRegistry.spec(permissionId) != null) {
                ApiPermissionRequestOutcome.UnsupportedInMinimalMode
            } else {
                ApiPermissionRequestOutcome.UnknownPermission
            }
        val granted: (String) -> Boolean = { permission -> permissionGranted(permission) }
        if (PermissionRegistry.isGranted(spec, granted)) return ApiPermissionRequestOutcome.AlreadyGranted
        val launched = when (spec.authType) {
            PermissionAuthType.RUNTIME_DIALOG ->
                com.obot.app.ui.PermissionRequestActivity.request(
                    context,
                    PermissionRegistry.launchPermissions(spec, android.os.Build.VERSION.SDK_INT),
                )
            PermissionAuthType.SPECIAL_SETTINGS -> runCatching {
                context.startActivity(
                    android.content.Intent(spec.authTarget)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                true
            }.getOrDefault(false)
            PermissionAuthType.APP_SETTINGS -> runCatching {
                context.startActivity(
                    android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(android.net.Uri.fromParts("package", context.packageName, null))
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                true
            }.getOrDefault(false)
        }
        return if (launched) ApiPermissionRequestOutcome.Launched else ApiPermissionRequestOutcome.LaunchFailed
    }

    override fun deleteMedia(mediaId: Long): Boolean =
        com.obot.app.device.DeviceCapabilityService.deleteMedia(context, mediaId)

    override fun listManagedFiles(path: String, limit: Int): ApiFilesListResult =
        com.obot.app.device.DeviceCapabilityService.listManagedFiles(context, path, limit)

    override fun readManagedFile(path: String): ApiFileReadResult =
        com.obot.app.device.DeviceCapabilityService.readManagedFile(context, path)

    override fun deleteManagedFile(path: String): ApiFileDeleteResult =
        com.obot.app.device.DeviceCapabilityService.deleteManagedFile(context, path)

    override fun writeAppFile(
        input: java.io.InputStream,
        declaredBytes: Long,
        contentType: String?,
        fileName: String?,
    ): ApiFileUploadResult =
        com.obot.app.device.DeviceCapabilityService.writeAppFile(context, input, declaredBytes, contentType, fileName)

    /** 同走单一探针（失败模式与状态视图一致：探测异常按未授予兜底）。 */
    override fun isAllFilesAccessGranted(): Boolean =
        permissionGrantProbe.isPermissionGranted(Manifest.permission.MANAGE_EXTERNAL_STORAGE)

    override fun queryContacts(query: String?, limit: Int, offset: Int): ApiContactsResult =
        com.obot.app.device.DeviceCapabilityService.queryContacts(context, query, limit, offset)

    override fun querySms(limit: Int, offset: Int): ApiSmsResult =
        com.obot.app.device.DeviceCapabilityService.querySms(context, limit, offset)

    override fun notificationsList(
        packageName: String?,
        sinceMs: Long?,
        limit: Int,
    ): ApiNotificationsResult {
        if (!com.obot.app.service.ObotNotificationListenerService.isConnected()) {
            return ApiNotificationsResult.Missing("notification_listener")
        }
        val items = JSONArray()
        com.obot.app.service.ObotNotificationCache.query(packageName, sinceMs, limit).forEach { record ->
            items.put(
                JSONObject()
                    .put("id", record.id)
                    .put("package", record.packageName)
                    .put("title", record.title)
                    .put("text", record.text)
                    .put("posted_at_ms", record.postedAtMs),
            )
        }
        return ApiNotificationsResult.Ready(
            JSONObject()
                .put("ok", true)
                .put("permission_granted", true)
                .put("notifications", items)
                .put("guidance", JSONObject.NULL),
        )
    }

    override fun capturePhoto(): ApiCameraCaptureResult =
        com.obot.app.device.DeviceCapabilityService.capturePhoto(context)

    override fun currentLocation(): ApiLocationResult =
        com.obot.app.device.DeviceCapabilityService.currentLocation(context)

    override fun dialPhone(number: String): ApiDialResult =
        com.obot.app.device.DeviceCapabilityService.dialPhone(context, number)

    override fun clearNotificationsCache() =
        com.obot.app.service.ObotNotificationCache.clear()

    override fun screenJson(): JSONObject =
        com.obot.app.device.DeviceCapabilityService.screenJson(context, store.loadConfig().keepAwakeEnabled)

    override fun setKeepAwake(enabled: Boolean): Boolean =
        com.obot.app.device.DeviceCapabilityService.setKeepAwake(context, enabled)

    override fun wakeScreen(dismissSwipe: Boolean): ApiScreenWakeResult =
        StandaloneAgentHost.wakeScreen(context, dismissSwipe)

    override fun uploadFile(
        input: java.io.InputStream,
        declaredBytes: Long,
        contentType: String?,
        fileName: String?,
    ): ApiFileUploadResult =
        com.obot.app.device.DeviceCapabilityService.uploadFile(context, input, declaredBytes, contentType, fileName)

    override fun captureScreenshot(maxShortSide: Int, quality: Int): ApiScreenshot {
        val service = ObotAccessibilityService.instance
            ?: return ApiScreenshot.Failed("无障碍服务未就绪")
        if (service.isDeviceLocked()) return ApiScreenshot.Locked
        val observer = AccessibilityUiObserver(serviceProvider = { service })
        val protectedWindow = { store.loadConfig().riskGuardEnabled && observer.snapshot().passwordField }
        if (protectedWindow()) return ApiScreenshot.SecureFrame
        return when (val shot = service.captureOnDemandShot(maxShortSidePx = maxShortSide, jpegQuality = quality)) {
            is CaptureShotResult.Success -> when {
                service.isDeviceLocked() -> ApiScreenshot.Locked
                protectedWindow() -> ApiScreenshot.SecureFrame
                else -> ApiScreenshot.Jpeg(
                    bytes = Base64.decode(shot.jpegBase64, Base64.DEFAULT),
                    width = shot.width,
                    height = shot.height,
                )
            }
            is CaptureShotResult.SecureBlocked -> ApiScreenshot.SecureFrame
            CaptureShotResult.RateLimited -> ApiScreenshot.Failed("截图被系统限频，请稍后重试")
            is CaptureShotResult.Failed -> ApiScreenshot.Failed(shot.reason)
        }
    }

    override fun installedApps(query: String): List<Pair<String, String>> {
        val scope = store.loadConfig().scopeMode
        return ApiApps.byScope(InstalledAppResolver.listInstalledApps(context, query)) { pkg ->
            AgentPackages.isPackageAllowed(pkg, scope)
        }
    }

    override fun readinessJson(): JSONObject {
        val service = ObotAccessibilityService.instance
        val config = runCatching { store.loadConfig() }.getOrNull()
        val probe = AndroidTtsHealthProbe(context) {}
        val report: CheckupReport = try {
            ReadinessDiagnostics.evaluate(
                ReadinessCollector.collect(
                    context = context,
                    serviceState = com.obot.app.service.SharingState(connected = service != null),
                    peripheral = StandaloneAgentHost.peripheralState.value,
                    config = config,
                    localDataError = null,
                    ttsProbe = probe,
                ),
            )
        } catch (error: Exception) {
            ReadinessDiagnostics.evaluate(com.obot.app.ui.ReadinessInput())
        } finally {
            probe.shutdown()
        }
        val minimalMode = config?.minimalMode
            ?: runCatching { store.loadConfig().minimalMode }.getOrDefault(false)
        return ApiReadiness.toJson(report = report, minimalMode = minimalMode)
    }

    override fun auditEntries(limit: Int): JSONArray =
        ApiAuditLog(File(context.filesDir, ApiAuditLog.DIRECTORY)).recent(limit)

    override fun resolveElement(target: String, signature: String?): ApiElementResolution {
        val query = target.trim()
        if (query.isEmpty()) return ApiElementResolution.NotFound("", "目标标识为空")
        val service = ObotAccessibilityService.instance
            ?: return ApiElementResolution.NotFound(query, "无障碍服务未就绪")
        val allowProtected = !store.loadConfig().riskGuardEnabled
        val observer = AccessibilityUiObserver(
            serviceProvider = { service },
            protectedFieldsAllowed = { allowProtected },
        )
        val live = observer.observeIndexed()
            ?: return ApiElementResolution.NotFound(query, "当前无可读应用窗口")
        // A20：@编号 只在客户端看到的签名与当屏最新结构树一致时才可信；
        // 页面同包跳变后拒绝执行，要求重新观测，绝不把旧编号落到新控件。
        val liveSignature = live.referenceSignature()
        if (com.obot.app.agent.ElementRefSignature.isStale(query, signature, liveSignature)) {
            return ApiElementResolution.Stale(query)
        }
        return when (val resolution = ElementTargetResolver.resolve(query, live.elements, allowProtected, requireInteractive = true)) {
            is TargetResolution.Matched -> ApiElementResolution.Resolved(
                action = AgentAction.Tap(resolution.centerX, resolution.centerY),
                ref = resolution.element.ref.takeIf { it != "@0" },
                label = resolution.element.label.takeUnless { resolution.element.password },
                matchedBy = resolution.matchedBy,
                observedSignature = liveSignature,
            )
            is TargetResolution.Ambiguous -> ApiElementResolution.Ambiguous(
                target = query,
                candidates = resolution.candidateDescriptions(),
            )
            is TargetResolution.NotFound -> ApiElementResolution.NotFound(
                target = query,
                hint = resolution.diagnosticHint,
                candidates = resolution.candidates.map { "${it.ref} ${it.label}".trim() },
            )
        }
    }

    override fun executeElement(element: ApiElementResolution.Resolved): ExecutionResult =
        StandaloneAgentHost.executeAtomicAction(element.action, store.loadConfig().riskGuardEnabled, element.observedSignature)

    override fun openUrl(uri: String): ApiOpenUrlResult = openUrlInternal(uri, resetStop = true)

    override fun openUrlForBatch(uri: String, resetStop: Boolean): ApiOpenUrlResult =
        openUrlInternal(uri, resetStop)

    private fun openUrlInternal(uri: String, resetStop: Boolean): ApiOpenUrlResult {
        val clean = uri.trim()
        val scope = runCatching { store.loadConfig().scopeMode }.getOrDefault(AgentScopeMode.DEV_TEST)
        val allowed = when (val resolution = LaunchUriPolicy.resolve(context, clean, scope)) {
            is UriTargetResolution.Denied ->
                return ApiOpenUrlResult(ok = false, allowed = false, reason = resolution.reason)
            is UriTargetResolution.Unresolved ->
                return ApiOpenUrlResult(ok = false, reason = resolution.reason)
            is UriTargetResolution.Allowed -> resolution
        }
        val launched = StandaloneAgentHost.executeAtomicAction(
            action = AgentAction.Launch(clean),
            riskGuardEnabled = store.loadConfig().riskGuardEnabled,
            launch = { _, stop ->
                launchResolvedUri(
                    context = context,
                    resolution = allowed,
                    foregroundProvider = { StandaloneAgentHost.currentForegroundPackage() },
                    stop = stop,
                )
            },
            resetStop = resetStop,
        )
        if (!launched.ok) {
            return ApiOpenUrlResult(ok = false, reason = launched.reason, errorCode = launched.error?.code)
        }
        val foreground = launched.foregroundPackage.ifBlank { allowed.receiverPackage }
        return ApiOpenUrlResult(ok = true, foregroundPackage = foreground)
    }

    override fun clipboardReadRequiresFocus(): Boolean = !clipboardForegroundProbe(context)

    override fun clipboardRead(): ApiClipboardReadResult {
        // 自身已在前台时无需拉起瞬态页，直接读取；后台读取必须占用宿主全局执行槽，
        // 防止瞬态聚焦窗打断在途点击/输入/截图/前台校验（t0230）。
        if (clipboardForegroundProbe(context)) return readClipboardDirect()
        return StandaloneAgentHost.withAtomicExecutionSlot { stop ->
            if (clipboardForegroundProbe(context)) {
                readClipboardDirect()
            } else if (clipboardLockedProbe(context)) {
                ApiClipboardReadResult.Locked
            } else {
                when (val outcome = clipboardFocusReaderFactory(context).readWithFocus(stop)) {
                    is ClipboardFocusReadResult.Read -> ApiClipboardReadResult.Read(outcome.text)
                    ClipboardFocusReadResult.TimedOut -> ApiClipboardReadResult.TimedOut
                    is ClipboardFocusReadResult.Failed -> ApiClipboardReadResult.Unavailable(outcome.reason)
                }
            }
        } ?: ApiClipboardReadResult.Busy
    }

    private fun readClipboardDirect(): ApiClipboardReadResult {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return ApiClipboardReadResult.Unavailable("剪贴板服务不可用")
        return try {
            ApiClipboardReadResult.Read(readClipboardPlainText(context, manager))
        } catch (error: Exception) {
            ApiClipboardReadResult.Unavailable("读取剪贴板失败：${error.message ?: error.javaClass.simpleName}")
        }
    }

    override fun clipboardWrite(text: String): Boolean = runCatching {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        manager.setPrimaryClip(sensitivePlainClip(text, CLIPBOARD_LABEL))
        true
    }.getOrDefault(false)

    override fun memoryJson(): JSONObject = JSONObject().apply {
        runCatching { store.loadMemory() }.getOrDefault(emptyMap()).forEach { (key, value) -> put(key, value) }
    }

    override fun putMemory(key: String, value: String): Boolean =
        store.putMemory(key, value, maxEntries = ApiMemoryPolicy.MAX_ENTRIES)

    override fun deleteMemory(key: String): Boolean =
        runCatching { store.removeMemory(key) }.getOrDefault(false)

    override fun minimalModeEnabled(): Boolean = store.loadConfig().minimalMode

    override fun exportBackup(passphrase: String): String? = runCatching {
        store.exportBackup(passphrase.toCharArray()) { state ->
            val defaults = AgentConfig()
            state.copy(
                config = state.config.copy(
                    vlmProfiles = emptyList(), activeVlmProfileId = null,
                    apiEnabled = defaults.apiEnabled, apiPort = defaults.apiPort,
                    riskGuardEnabled = defaults.riskGuardEnabled,
                    deviceId = "", deviceName = "", minimalMode = false,
                ),
                records = emptyList(),
            )
        }
    }.getOrNull()

    override fun importBackup(backup: String, passphrase: String): ApiBackupImportResult = try {
        store.restoreBackup(backup, passphrase.toCharArray()) { current, replacement ->
            val config = current.config
            require(replacement.config.settingsValidationError() == null)
            require(replacement.memory.size <= ApiMemoryPolicy.MAX_ENTRIES)
            require(replacement.memory.all { (key, value) -> ApiMemoryPolicy.putError(key, value) == null })
            replacement.copy(
                config = replacement.config.copy(
                    vlmProfiles = config.vlmProfiles, activeVlmProfileId = config.activeVlmProfileId,
                    apiEnabled = config.apiEnabled, apiPort = config.apiPort,
                    riskGuardEnabled = config.riskGuardEnabled,
                    deviceId = config.deviceId, deviceName = config.deviceName,
                    minimalMode = config.minimalMode,
                ),
                records = current.records,
            )
        }
        ApiBackupImportResult.OK
    } catch (_: Exception) {
        ApiBackupImportResult.REJECTED
    }

    override fun clearRuntimeLogs(): Boolean? = StandaloneAgentHost.clearRuntimeLogsForApi(context, store)

    override fun voiceTranscript(): ApiVoiceTranscript =
        StandaloneAgentHost.latestVoiceTranscript()?.let {
            ApiVoiceTranscript(text = it.text, final = true, atMs = it.atMs)
        } ?: ApiVoiceTranscript()

    override fun phoneMicPermissionBlock(): OptionalPermissionSpec? {
        if (StandaloneAgentHost.isRecordPermissionGranted()) return null
        val snapshot = StandaloneAgentHost.peripheralState.value
        val usePhoneMic = com.obot.app.voice.VoiceRoutingPolicy.usePhoneMic(
            store.loadConfig().voiceSourceMode,
            snapshot.connected,
            snapshot.micState,
        )
        if (!usePhoneMic) return null
        return PermissionRegistry.spec("microphone_record")
    }

    override fun listenForTranscript(timeoutMs: Long): ApiVoiceListenResult =
        voiceListenResultOf(StandaloneAgentHost.captureVoiceTranscript(context, store, timeoutMs))

    override fun pointerPolicy(): String =
        runCatching { store.loadConfig().pointerPolicy.storageValue }
            .getOrDefault(BlePointerPolicy.AUTO.storageValue)

    override fun themeMode(): String =
        runCatching { store.loadConfig().themeMode.storageValue }.getOrDefault(ThemeMode.SYSTEM.storageValue)

    override fun applyThemeMode() {
        runCatching { ThemePreferences.applySaved(context) }
    }

    override fun applyVoiceSourceMode() {
        runCatching { StandaloneAgentHost.syncVoiceSourceMode(store.loadConfig().voiceSourceMode) }
    }

    /**
     * 监听热切换在响应写出后异步执行：关闭或改端口时不能让当前工作线程在响应 flush 前自杀。
     */
    override fun syncApiListener(expected: AgentConfig, reservedSocket: java.net.ServerSocket?) {
        val appContext = context.applicationContext
        Thread({
            runCatching { OpenApiServiceHost.sync(appContext, store, reservedSocket, expected) }
                .onFailure { runCatching { reservedSocket?.close() } }
        }, "obot-api-listener-sync").apply { isDaemon = true }.start()
    }

    private fun com.obot.app.agent.RunResult.toApiResult(): ApiTaskResult = ApiTaskResult(
        status = status,
        steps = stepsExecuted,
        reply = reply,
        blockedReason = blockedReason,
        notes = notes,
        noteProgress = noteProgress,
        runtimeLogId = runtimeLogId,
    )

    private companion object {
        const val MAX_HISTORY = 200
        const val CLIPBOARD_LABEL = "欧宝剪贴板"
    }
}

/**
 * 前台保活服务托管的内置 HTTP API：随「电脑控制」开关启停，服务销毁立即停止监听。
 * 单例控制器保留跨配置刷新的 API 任务账本；监听期间同步维护 `_obot._tcp` 广播。
 */
/** 有界语音监听结果到 API 结果的唯一映射：捕获/真超时/占用/启动失败严格区分。 */
internal fun voiceListenResultOf(outcome: com.obot.app.agent.VoiceTranscriptOutcome): ApiVoiceListenResult =
    when (outcome) {
        is com.obot.app.agent.VoiceTranscriptOutcome.Captured -> ApiVoiceListenResult.Completed(
            ApiVoiceTranscript(
                text = outcome.record.text,
                final = true,
                atMs = outcome.record.atMs,
            ),
        )
        com.obot.app.agent.VoiceTranscriptOutcome.TimedOut -> ApiVoiceListenResult.Completed(
            ApiVoiceTranscript(timedOut = true),
        )
        com.obot.app.agent.VoiceTranscriptOutcome.Busy -> ApiVoiceListenResult.Busy
        com.obot.app.agent.VoiceTranscriptOutcome.StartFailed,
        com.obot.app.agent.VoiceTranscriptOutcome.Interrupted,
        -> ApiVoiceListenResult.StartFailed
    }

/** 自身前台判定：优先无障碍当屏活动窗口；无服务实例时按后台处理走瞬态聚焦。 */
private fun defaultClipboardSelfForeground(@Suppress("UNUSED_PARAMETER") context: Context): Boolean {
    val service = ObotAccessibilityService.instance ?: return false
    val snapshot = AccessibilityUiObserver(serviceProvider = { service }, transitionRetries = 0).snapshot()
    return AgentPackages.isSelfPackage(snapshot.foregroundPackage)
}

/** 锁屏或息屏前置判定：不拉起瞬态页，直接返回明确不可用。 */
private fun defaultClipboardLocked(context: Context): Boolean {
    val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
    val power = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
    return keyguard?.isKeyguardLocked == true || power?.isInteractive == false
}

internal object OpenApiServiceHost {
    private val manager = OpenApiServerManager(auditLog = { auditLog })
    private var controller: OpenApiController? = null
    private var runtime: StandaloneOpenApiRuntime? = null
    private var auditLog: ApiAuditLog? = null
    @Volatile
    private var appContext: android.content.Context? = null
    private var activeStore: LocalAgentStore? = null
    private var networkMonitor: LanNetworkMonitor? = null
    private val lanEndpointVersionFlow = MutableStateFlow(0L)
    private val listenerRunningFlow = MutableStateFlow(false)

    /** 网络变化计数器：供极简面板与设置页在局域网地址变更时实时刷新展示 URL。 */
    val lanEndpointVersion: StateFlow<Long> = lanEndpointVersionFlow.asStateFlow()

    /** HTTP 监听运行态流：随无障碍连接或远端开关同步刷新界面，避免状态滞后。 */
    val listenerRunning: StateFlow<Boolean> = listenerRunningFlow.asStateFlow()

    /** 可用局域网 IPv4 提供器；单测可替换以驱动地址集合变更而不依赖真机网卡。 */
    @Volatile
    internal var lanIpv4Provider: () -> Set<String> = { OpenApiEndpoints.ipv4Addresses().toSet() }

    /** 网络监听工厂；单测可注入替身断言 NetworkCallback 注册/注销与回调接线。 */
    @Volatile
    internal var networkMonitorFactory: ((Context, () -> Unit) -> LanNetworkMonitor)? = null

    /**
     * mDNS 生命周期协调器。生产实现走 `NsdManager`；JVM 单测整体替换为内存 publisher/registry，
     * 以覆盖开启注册、改名/链路刷新与关闭注销的真实接线。
     */
    @Volatile
    internal var discovery: DiscoveryController = defaultDiscoveryController()

    /** 无障碍前台服务是否在位；JVM 单测可替换，生产直读服务单例。 */
    internal var accessibilityBoundProbe: () -> Boolean = { ObotAccessibilityService.instance != null }

    /** 测试接缝：替换无障碍服务恢复时读取配置使用的 SecretStore；生产默认 AndroidKeystoreSecretStore。 */
    @Volatile
    internal var secretStoreFactory: ((Context) -> com.obot.app.agent.SecretStore)? = null

    private fun defaultDiscoveryController(): DiscoveryController = DiscoveryController(
        publisherFactory = { ctx ->
            LanDiscoveryPublisher(
                NsdManagerRegistry(
                    ctx,
                    onState = { state, detail -> discovery.onRegistryState(state, detail) },
                ),
            )
        },
        identityProvider = ::discoveryIdentity,
        peripheralStates = StandaloneAgentHost.peripheralState,
        ipv4AddressesProvider = { lanIpv4Provider() },
    )

    @Synchronized
    fun sync(
        context: Context,
        store: LocalAgentStore,
        reservedSocket: java.net.ServerSocket? = null,
        expected: AgentConfig? = null,
    ): Boolean {
        val config = runCatching { store.loadConfig() }.getOrNull()
        if (config == null) {
            reservedSocket?.close()
            return stop()
        }
        if (expected != null && (config.apiEnabled != expected.apiEnabled || config.apiPort != expected.apiPort)) {
            reservedSocket?.close()
            return manager.isRunning()
        }
        if (!config.apiEnabled) {
            reservedSocket?.close()
            return stop()
        }
        if (reservedSocket != null && reservedSocket.localPort != config.apiPort) {
            reservedSocket.close()
            return manager.isRunning()
        }
        if (!accessibilityBoundProbe()) {
            reservedSocket?.close()
            manager.stop()
            stopDiscovery()
            listenerRunningFlow.value = false
            return false
        }
        val currentRuntime = runtime ?: StandaloneOpenApiRuntime(context.applicationContext, store).also {
            runtime = it
        }
        val auditRoot = File(context.filesDir, ApiAuditLog.DIRECTORY)
        val currentAudit = sharedAuditLog(context)
        val currentController = controller ?: OpenApiController(
            runtime = currentRuntime,
            auditLog = currentAudit,
        ).also { controller = it }
        val running = manager.apply(
            enabled = true,
            port = config.apiPort,
            controller = currentController,
            auditRoot = auditRoot,
            reservedSocket = reservedSocket,
        )
        if (running) startDiscovery(context, store) else stopDiscovery()
        listenerRunningFlow.value = running
        return running
    }

    /** 改名、链路或外设状态变化后刷新广播；未开启时不做任何事。 */
    fun refreshDiscovery(store: LocalAgentStore) {
        discovery.refresh(store)
    }

    /** 手机本机改风险开关同样写入审计（来源标记为 local-ui），复用同一审计实例与文件锁。 */
    fun auditRiskGuardChange(context: Context, oldValue: Boolean, newValue: Boolean) {
        if (oldValue == newValue) return
        sharedAuditLog(context).appendSettingChange(
            field = "risk_guard_enabled",
            oldValue = oldValue.toString(),
            newValue = newValue.toString(),
            source = "local-ui",
        )
    }

    /** 单一审计实例：请求行与设置变更行共用同一把按文件共享的锁。 */
    @Synchronized
    private fun sharedAuditLog(context: Context): ApiAuditLog = auditLog ?: ApiAuditLog(
        File(context.filesDir, ApiAuditLog.DIRECTORY),
    ).also { auditLog = it }

    @Synchronized
    fun stop(): Boolean {
        manager.stop()
        stopDiscovery()
        listenerRunningFlow.value = false
        return false
    }

    fun isRunning(): Boolean = manager.isRunning()

    fun boundPort(): Int = manager.boundPort()

    /** 当前 mDNS 注册状态；注册失败时设置页与诊断据此报告「发现不可用」。 */
    fun discoveryState(): DiscoveryState = discovery.state

    /** 最近一次 mDNS 注册/注销失败的诊断文本。 */
    fun discoveryStateDetail(): String? = discovery.stateDetail

    /** 测试隔离：停止监听/广播并清空缓存实例，避免单例状态跨用例串扰。 */
    @Synchronized
    internal fun resetForTest() {
        manager.stop()
        stopDiscovery()
        controller = null
        runtime = null
        auditLog = null
        appContext = null
        activeStore = null
        accessibilityBoundProbe = { ObotAccessibilityService.instance != null }
        secretStoreFactory = null
        lanIpv4Provider = { OpenApiEndpoints.ipv4Addresses().toSet() }
        networkMonitorFactory = null
        OpenApiEndpoints.resetForTest()
        discovery = defaultDiscoveryController()
        lanEndpointVersionFlow.value = 0L
        listenerRunningFlow.value = false
    }

    /** 当前广播身份；未开启监听时为 null。测试与诊断可直接读取。 */
    fun discoveryIdentity(store: LocalAgentStore): DiscoveryIdentity? {
        if (!runCatching { store.loadConfig().apiEnabled }.getOrDefault(false)) return null
        val config = runCatching { store.deviceConfig() }.getOrNull() ?: return null
        val snapshot = StandaloneAgentHost.peripheralState.value
        return DiscoveryIdentity(
            deviceId = config.deviceId,
            deviceName = config.deviceName,
            port = config.apiPort,
            edition = OpenApiController.EDITION_STANDALONE,
            minimalMode = config.minimalMode,
            peripheral = peripheralIdentityOf(snapshot) {
                // 广播板号与端点/面板同源：快照板号或已绑候选解析，解析为空才回旧标签。
                val candidates = appContext?.let { ctx ->
                    runCatching {
                        com.obot.app.bridge.BleDeviceDiscovery(ctx).bondedCandidates()
                    }.getOrDefault(emptyList())
                }.orEmpty()
                com.obot.app.agent.resolveBondedBoardId(snapshot, candidates)
                    .ifBlank { bondedPeripheralLabel().orEmpty() }
                    .takeIf { it.isNotBlank() }
            },
            link = peripheralLinkOf(snapshot),
        )
    }

    internal fun bondedPeripheralLabel(): String? = runCatching {
        val ctx = appContext ?: return@runCatching null
        val discovery = com.obot.app.bridge.BleDeviceDiscovery(ctx)
        val device = discovery.bondedCandidates().firstOrNull()
        device?.name?.takeIf { name -> name.isNotBlank() } ?: device?.address
    }.getOrNull()

    private fun startDiscovery(context: Context, store: LocalAgentStore) {
        val appCtx = context.applicationContext
        appContext = appCtx
        activeStore = store
        if (networkMonitor == null) {
            val monitor = networkMonitorFactory?.invoke(appCtx) { handleNetworkChanged() }
                ?: LanNetworkMonitor(appCtx) { handleNetworkChanged() }
            networkMonitor = monitor
            monitor.start()
        }
        discovery.start(appCtx, store)
    }

    @Synchronized
    private fun stopDiscovery() {
        networkMonitor?.stop()
        networkMonitor = null
        activeStore = null
        discovery.stop()
    }

    private fun handleNetworkChanged() {
        val store = synchronized(this) { activeStore }
        if (store != null) {
            runCatching { discovery.refresh(store) }
                .onFailure { android.util.Log.w("OpenApiServiceHost", "网络变化刷新 mDNS 失败: ${it.message}") }
        }
        lanEndpointVersionFlow.update { it + 1 }
    }

    /** 测试触发网络变化信号：刷新活跃发现并递增界面 URL 刷新版本号。 */
    internal fun notifyNetworkChangedForTest() {
        handleNetworkChanged()
    }
}
