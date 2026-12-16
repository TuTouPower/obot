package com.obot.app.api

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log

/** 系统网络回调注册接口：生产直连 `ConnectivityManager`，单测可注入替身。 */
internal interface NetworkCallbackRegistrar {
    fun register(request: NetworkRequest, callback: ConnectivityManager.NetworkCallback)
    fun unregister(callback: ConnectivityManager.NetworkCallback)
}

private class AndroidNetworkCallbackRegistrar(
    private val manager: ConnectivityManager,
) : NetworkCallbackRegistrar {
    override fun register(request: NetworkRequest, callback: ConnectivityManager.NetworkCallback) =
        manager.registerNetworkCallback(request, callback)

    override fun unregister(callback: ConnectivityManager.NetworkCallback) =
        manager.unregisterNetworkCallback(callback)
}

/**
 * 局域网链路生命周期监听：关注 `WIFI` 与 `ETHERNET`，不要求 `NET_CAPABILITY_VALIDATED` 或
 * `NET_CAPABILITY_INTERNET`，确保纯内网无外网路由或蜂窝数据作为默认网络时仍能感知 IP 变化。
 * `stop()` 后立即置空活跃引用并忽略迟到回调，防止关闭监听后残留重注册。
 */
internal class LanNetworkMonitor(
    context: Context,
    private val registrarFactory: (Context) -> NetworkCallbackRegistrar? = { ctx ->
        runCatching { ctx.getSystemService(ConnectivityManager::class.java) }.getOrNull()
            ?.let(::AndroidNetworkCallbackRegistrar)
    },
    private val onNetworkChanged: () -> Unit,
) {
    private val appContext = context.applicationContext
    private val lock = Any()
    private var registrar: NetworkCallbackRegistrar? = null
    private var activeCallback: ConnectivityManager.NetworkCallback? = null

    fun start() {
        val reg: NetworkCallbackRegistrar
        val callback: ConnectivityManager.NetworkCallback
        synchronized(lock) {
            if (activeCallback != null) return
            reg = registrarFactory(appContext) ?: return
            callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    dispatchIfActive(this)
                }

                override fun onLinkPropertiesChanged(
                    network: android.net.Network,
                    linkProperties: android.net.LinkProperties,
                ) {
                    dispatchIfActive(this)
                }

                override fun onLost(network: android.net.Network) {
                    dispatchIfActive(this)
                }

                override fun onUnavailable() {
                    dispatchIfActive(this)
                }
            }
            registrar = reg
            activeCallback = callback
        }
        val request = buildLanNetworkRequest()
        val registered = runCatching { reg.register(request, callback) }
            .onFailure { error ->
                Log.w(TAG, "注册局域网链路回调失败: ${error.message}")
                synchronized(lock) {
                    if (activeCallback === callback) {
                        activeCallback = null
                        registrar = null
                    }
                }
            }.isSuccess
        if (registered) {
            val cancelledDuringRegister = synchronized(lock) { activeCallback !== callback }
            if (cancelledDuringRegister) {
                runCatching { reg.unregister(callback) }
                    .onFailure { Log.w(TAG, "并发停用后撤销局域网链路回调失败: ${it.message}") }
            }
        }
    }

    fun stop() {
        val reg: NetworkCallbackRegistrar?
        val callback: ConnectivityManager.NetworkCallback
        synchronized(lock) {
            callback = activeCallback ?: return
            reg = registrar
            activeCallback = null
            registrar = null
        }
        runCatching { reg?.unregister(callback) }
            .onFailure { Log.w(TAG, "注销局域网链路回调失败: ${it.message}") }
    }

    private fun dispatchIfActive(source: ConnectivityManager.NetworkCallback) {
        val active = synchronized(lock) { activeCallback === source }
        if (!active) return
        onNetworkChanged()
    }

    companion object {
        private const val TAG = "ObotLanNetworkMonitor"

        internal fun buildLanNetworkRequest(): NetworkRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            .build()
    }
}
