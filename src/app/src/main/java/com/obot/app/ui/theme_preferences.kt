package com.obot.app.ui

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

internal enum class ThemeMode(val storageValue: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark");

    fun toNightMode(): Int = when (this) {
        SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
        DARK -> AppCompatDelegate.MODE_NIGHT_YES
    }

    companion object {
        fun fromStorage(raw: String?): ThemeMode =
            entries.firstOrNull { it.storageValue == raw } ?: SYSTEM
    }
}

internal object ThemePreferences {
    internal const val PREFS_NAME = "obot_ui_prefs"
    internal const val KEY_THEME_MODE = "theme_mode"

    /**
     * 配置存储接缝：生产由各 Activity 以自身 SecretStore 注入（与测试内存存储同源），
     * 未注入时回落默认 Keystore 存储。主题本体自 t0198 起存于加密配置快照。
     */
    @Volatile
    internal var configStoreProvider: ((Context) -> com.obot.app.agent.LocalAgentStore)? = null

    private fun store(context: Context): com.obot.app.agent.LocalAgentStore =
        configStoreProvider?.invoke(context)
            ?: com.obot.app.agent.LocalAgentStore(
                context.applicationContext,
                com.obot.app.agent.AndroidKeystoreSecretStore(context.applicationContext),
            )

    /** 主题读-改-写临界区：本机 UI 保存与开放 API PATCH 共用，旧值在锁内取得。 */
    private val lock = Any()

    fun load(context: Context): ThemeMode =
        runCatching { store(context).loadConfig().themeMode }
            .onFailure { android.util.Log.w("ThemePreferences", "theme_mode 读取失败，回落 SYSTEM: ${it.message}") }
            .getOrDefault(ThemeMode.SYSTEM)

    fun applySaved(context: Context): ThemeMode {
        val mode = load(context)
        if (AppCompatDelegate.getDefaultNightMode() != mode.toNightMode()) {
            AppCompatDelegate.setDefaultNightMode(mode.toNightMode())
        }
        return mode
    }

    /** 锁内读旧值并写入新值，返回真实旧值（t0158：杜绝锁外快照审计竞态）。 */
    fun replaceAndApply(context: Context, mode: ThemeMode): ThemeMode =
        synchronized(lock) {
            var previous = load(context)
            store(context).updateConfig { config ->
                previous = config.themeMode
                config.copy(themeMode = mode)
            }
            if (AppCompatDelegate.getDefaultNightMode() != mode.toNightMode()) {
                AppCompatDelegate.setDefaultNightMode(mode.toNightMode())
            }
            previous
        }
}
