package com.obot.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.PowerManager
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.obot.app.R
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.PeripheralStatusSnapshot
import com.obot.app.bridge.BleControlGatt
import com.obot.app.service.AccessibilitySelfHeal
import com.obot.app.service.SharingState
import com.obot.app.voice.ApkAsrAssetProvider
import com.obot.app.voice.AsrAssetStatus
import com.obot.app.voice.OfflineTtsEngine
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import java.util.concurrent.atomic.AtomicBoolean

internal interface TtsHealthProbe {
    fun isEngineReady(): Boolean
    fun isChineseOfflineAvailable(): Boolean
    fun speakTestPhrase(text: String, onDone: () -> Unit, onError: (String) -> Unit)
    fun shutdown()
}

/** 复用生产 OfflineTtsEngine 的系统中文语音探测与试播包装。 */
internal class AndroidTtsHealthProbe(
    context: Context,
    onReadyChanged: () -> Unit,
) : TtsHealthProbe {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    private val engine = OfflineTtsEngine(context.applicationContext) {
        if (!closed.get()) mainHandler.post { if (!closed.get()) onReadyChanged() }
    }

    override fun isEngineReady(): Boolean = !closed.get() && engine.isReady()

    override fun isChineseOfflineAvailable(): Boolean =
        !closed.get() && engine.chineseOfflineAvailable()

    override fun speakTestPhrase(text: String, onDone: () -> Unit, onError: (String) -> Unit) {
        if (closed.get()) return
        engine.speak(
            text = text,
            onDone = {
                if (!closed.get()) mainHandler.post { if (!closed.get()) onDone() }
            },
            onError = { err ->
                if (!closed.get()) mainHandler.post { if (!closed.get()) onError(err) }
            },
        )
    }

    override fun shutdown() {
        if (closed.compareAndSet(false, true)) {
            engine.shutdown()
            mainHandler.removeCallbacksAndMessages(null)
        }
    }
}

internal object DisabledTtsHealthProbe : TtsHealthProbe {
    override fun isEngineReady(): Boolean = false
    override fun isChineseOfflineAvailable(): Boolean = false
    override fun speakTestPhrase(text: String, onDone: () -> Unit, onError: (String) -> Unit) = Unit
    override fun shutdown() = Unit
}

internal object ReadinessCollector {
    @Volatile
    internal var offlineAsrStatusOverride: AsrAssetStatus? = null

    @SuppressLint("MissingPermission")
    fun collect(
        context: Context,
        serviceState: SharingState,
        peripheral: PeripheralStatusSnapshot,
        config: AgentConfig?,
        localDataError: String?,
        ttsProbe: TtsHealthProbe,
        offlineAsrStatus: AsrAssetStatus? = null,
    ): ReadinessInput {
        val enabledServices = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
        }.getOrNull()
        val a11ySnapshot = AccessibilitySelfHeal.snapshot(context, enabledServices)
        val a11yRegistered = AccessibilitySelfHeal.isRegistered(
            enabledServices,
            AccessibilitySelfHeal.componentName(context),
        )
        val notificationPermissionGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        val bluetoothGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        val recordAudioGranted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val bluetoothEnabled = runCatching {
            @Suppress("DEPRECATION")
            BluetoothAdapter.getDefaultAdapter()?.isEnabled == true
        }.getOrDefault(false)
        val bluetoothScanGranted = BlePermissions.missing(context, BlePermissions.scan()).isEmpty()
        val batteryOptimizationIgnored = runCatching {
            context.getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(context.packageName) == true
        }.getOrDefault(false)
        val hasBondedPeripheral = if (!bluetoothGranted) {
            false
        } else {
            runCatching {
                @Suppress("DEPRECATION")
                (BluetoothAdapter.getDefaultAdapter()?.bondedDevices ?: emptySet()).any {
                    it.name?.startsWith(BleControlGatt.DEVICE_NAME_PREFIX) == true
                }
            }.getOrDefault(false)
        }
        val effectiveConfig = config ?: AgentConfig()
        val offlineAsr = offlineAsrStatus ?: offlineAsrStatusOverride ?: ApkAsrAssetProvider(context).status()
        val activeProfile = effectiveConfig.activeVlmProfile()
        return ReadinessInput(
            accessibilityBound = serviceState.connected,
            accessibilityRegistered = a11yRegistered,
            hasWriteSecureSettings = a11ySnapshot.hasWriteSecureSettings,
            notificationPermissionGranted = notificationPermissionGranted,
            notificationsEnabled = notificationPermissionGranted && a11ySnapshot.notificationsEnabled,
            batteryOptimizationIgnored = batteryOptimizationIgnored,
            bluetoothEnabled = bluetoothEnabled,
            bluetoothScanGranted = bluetoothScanGranted,
            bluetoothLocationRelevant = BlePermissions.requiresLocationServices(),
            bluetoothLocationServicesEnabled = BlePermissions.locationServicesEnabled(context),
            bluetoothConnectGranted = bluetoothGranted,
            hasBondedPeripheral = hasBondedPeripheral,
            peripheralConnected = peripheral.connected,
            peripheralHidReady = !peripheral.connected || peripheral.hidReady,
            peripheralSummary = peripheral.linkSummary,
            peripheralError = peripheral.lastError,
            blePaired = peripheral.blePaired,
            pairingWindowOpen = peripheral.pairingWindowOpen,
            pairingWindowRemainingSec = peripheral.pairingWindowRemainingSec,
            ttsEngineReady = ttsProbe.isEngineReady(),
            chineseOfflineTtsAvailable = ttsProbe.isChineseOfflineAvailable(),
            offlineAsrReady = offlineAsr.ready,
            offlineAsrError = offlineAsr.detail,
            activeWakeWord = peripheral.activeWakeWord,
            wakeWordsCount = peripheral.wakeWords.size,
            wakeCatalogError = peripheral.wakeCatalogError,
            peripheralMicState = peripheral.micState,
            voiceSourceMode = effectiveConfig.voiceSourceMode,
            recordAudioGranted = recordAudioGranted,
            localStoreHealthy = localDataError == null && config != null,
            localDataError = localDataError,
            vlmBaseUrlConfigured = activeProfile?.baseUrl?.isNotBlank() == true,
            vlmApiKeyConfigured = activeProfile?.apiKey?.isNotBlank() == true,
            vlmModelConfigured = activeProfile?.model?.isNotBlank() == true,
            vlmProfileCount = effectiveConfig.vlmProfiles.size,
            vlmValidationError = config?.vlmValidationError(),
            vlmProviderLabel = activeProfile?.providerLabel().orEmpty(),
            vlmModelName = activeProfile?.model.orEmpty(),
            minimalMode = effectiveConfig.minimalMode,
        )
    }
}

internal object ReadinessNavigator {
    fun buildTtsSettingsIntents(packageName: String): List<Intent> = listOf(
        Intent("com.android.settings.TTS_SETTINGS"),
        Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA),
        appDetailsIntent(packageName),
        Intent(Settings.ACTION_SETTINGS),
    )

    fun buildRecordPermissionSettingsIntents(packageName: String): List<Intent> = listOf(
        appDetailsIntent(packageName),
        Intent(Settings.ACTION_SETTINGS),
    )

    fun buildNotificationSettingsIntents(packageName: String): List<Intent> = listOf(
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
        appDetailsIntent(packageName),
        Intent(Settings.ACTION_SETTINGS),
    )

    private const val EXTRA_FRAGMENT_ARGS_KEY = ":settings:fragment_args_key"
    private const val EXTRA_SHOW_FRAGMENT_ARGS = ":settings:show_fragment_args"

    fun buildAccessibilitySettingsIntents(packageName: String): List<Intent> {
        val component = ComponentName(
            packageName,
            com.obot.app.service.ObotAccessibilityService::class.java.name,
        ).flattenToString()
        val args = Bundle().apply { putString(EXTRA_FRAGMENT_ARGS_KEY, component) }
        val accessibilitySettings = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .putExtra(EXTRA_FRAGMENT_ARGS_KEY, component)
            .putExtra(EXTRA_SHOW_FRAGMENT_ARGS, args)
        return listOf(
            accessibilitySettings,
            appDetailsIntent(packageName),
            Intent(Settings.ACTION_SETTINGS),
        )
    }

    fun buildBluetoothSettingsIntents(packageName: String): List<Intent> = listOf(
        Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
        appDetailsIntent(packageName),
        Intent(Settings.ACTION_SETTINGS),
    )

    fun buildBluetoothPermissionSettingsIntents(packageName: String): List<Intent> = listOf(
        appDetailsIntent(packageName),
        Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
        Intent(Settings.ACTION_SETTINGS),
    )

    fun buildLocationSettingsIntents(packageName: String): List<Intent> = listOf(
        Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS),
        appDetailsIntent(packageName),
        Intent(Settings.ACTION_SETTINGS),
    )

    fun buildBatteryOptimizationIntents(packageName: String): List<Intent> = listOf(
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        },
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        appDetailsIntent(packageName),
        Intent(Settings.ACTION_SETTINGS),
    )

    fun appDetailsIntent(packageName: String): Intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", packageName, null),
    )

    fun launchWithFallback(
        activity: Activity,
        candidates: List<Intent>,
        fallbackHint: String,
    ): String? {
        candidates.forEachIndexed { index, intent ->
            val ok = runCatching {
                activity.startActivity(intent)
            }.isSuccess
            if (ok) {
                return if (index == 0) null else fallbackHint
            }
        }
        return fallbackHint
    }
}

internal object ReadinessRenderer {
    fun bindLightTile(
        context: Context,
        card: MaterialCardView,
        titleView: TextView,
        badgeView: TextView,
        detailView: TextView,
        state: ReadinessLightState,
        highlighted: Boolean,
        onClick: () -> Unit,
    ) {
        val (bgColor, fgColor) = statusColors(context, state.severity)
        titleView.text = state.title
        badgeView.text = state.badgeText
        badgeView.setTextColor(fgColor)
        detailView.text = state.summary
        card.setCardBackgroundColor(bgColor)
        card.strokeColor = ContextCompat.getColor(
            context,
            if (highlighted) R.color.card_highlight_stroke else R.color.card_border,
        )
        card.strokeWidth = dp(context, if (highlighted) 2 else 1)
        card.setOnClickListener { onClick() }
    }

    @SuppressLint("SetTextI18n")
    fun renderCheckupItems(
        context: Context,
        container: LinearLayout,
        items: List<CheckupItem>,
        highlightedItemId: String?,
        onFixClick: (CheckupItem) -> Unit,
    ) {
        container.removeAllViews()
        val rowMargin = dp(context, 8)
        val pad = dp(context, 10)
        items.forEachIndexed { index, item ->
            val (bgColor, fgColor) = statusColors(context, item.severity)
            val isHighlighted = item.id == highlightedItemId
            val card = MaterialCardView(context).apply {
                radius = dp(context, 8).toFloat()
                setCardBackgroundColor(bgColor)
                strokeColor = ContextCompat.getColor(
                    context,
                    if (isHighlighted) R.color.card_highlight_stroke else R.color.card_border,
                )
                strokeWidth = dp(context, if (isHighlighted) 2 else 1)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (index > 0) topMargin = rowMargin
                }
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(pad, pad, pad, pad)
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                )
            }
            val title = TextView(context).apply {
                text = "${if (item.ready) "● 已就绪" else "● 待修复"} · ${item.title}"
                textSize = 13f
                setTextColor(fgColor)
            }
            val reason = TextView(context).apply {
                text = item.reason
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            }
            textCol.addView(title)
            textCol.addView(reason)
            row.addView(textCol)

            if (item.fixAction != QuickFixAction.NONE && item.fixLabel.isNotBlank()) {
                val button = MaterialButton(
                    context,
                    null,
                    com.google.android.material.R.attr.materialButtonOutlinedStyle,
                ).apply {
                    text = item.fixLabel
                    textSize = 12f
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        marginStart = dp(context, 8)
                    }
                    setOnClickListener { onFixClick(item) }
                }
                row.addView(button)
            }
            card.addView(row)
            container.addView(card)
        }
    }

    private fun statusColors(context: Context, severity: ReadinessSeverity): Pair<Int, Int> {
        val bgRes = when (severity) {
            ReadinessSeverity.READY -> R.color.status_ready_bg
            ReadinessSeverity.WARNING -> R.color.status_warn_bg
            ReadinessSeverity.ERROR -> R.color.status_error_bg
        }
        val fgRes = when (severity) {
            ReadinessSeverity.READY -> R.color.status_ready_fg
            ReadinessSeverity.WARNING -> R.color.status_warn_fg
            ReadinessSeverity.ERROR -> R.color.status_error_fg
        }
        return ContextCompat.getColor(context, bgRes) to ContextCompat.getColor(context, fgRes)
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
}
