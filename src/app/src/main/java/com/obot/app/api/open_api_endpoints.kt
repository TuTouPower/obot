package com.obot.app.api

import java.net.NetworkInterface

/**
 * 面向外部 Agent 的可访问地址展示；只列本机可用非回环/非链路本地 IPv4，
 * 并排除蜂窝(rmnet)/USB/蓝牙等非局域网接口，避免把不可达或非预期的地址当推荐端点。
 */
internal object OpenApiEndpoints {
    /** 测试接缝：替换底层接口与地址枚举，覆盖网络变化刷新与过滤分支。 */
    @Volatile
    internal var networkInterfacesProvider: (() -> List<Pair<String, List<String>>>)? = null

    fun ipv4Addresses(): List<String> = ipv4AddressesFrom(currentInterfaces())

    fun urls(port: Int): List<String> = ipv4Addresses().map { "http://$it:$port" }

    fun display(port: Int): String = urls(port).firstOrNull() ?: "http://127.0.0.1:$port"

    internal fun ipv4AddressesFrom(interfaces: List<Pair<String, List<String>>>): List<String> =
        interfaces
            .filter { (name, _) -> !isNonWifiInterface(name) }
            .flatMap { (_, addresses) -> addresses }
            .filter { isUsableIpv4(it) }
            .distinct()
            .sorted()

    internal fun urlsFrom(interfaces: List<Pair<String, List<String>>>, port: Int): List<String> =
        ipv4AddressesFrom(interfaces).map { "http://$it:$port" }

    internal fun displayFrom(interfaces: List<Pair<String, List<String>>>, port: Int): String =
        urlsFrom(interfaces, port).firstOrNull() ?: "http://127.0.0.1:$port"

    internal fun resetForTest() {
        networkInterfacesProvider = null
    }

    private fun currentInterfaces(): List<Pair<String, List<String>>> {
        networkInterfacesProvider?.let { return it() }
        val addresses = runCatching { NetworkInterface.getNetworkInterfaces().toList() }.getOrDefault(emptyList())
        return addresses.mapNotNull { iface ->
            runCatching {
                val name = iface.name.orEmpty()
                if (isNonWifiInterface(name)) return@runCatching null
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) return@runCatching null
                name to iface.inetAddresses.toList().map { it.hostAddress.orEmpty() }
            }.getOrNull()
        }
    }

    private fun isNonWifiInterface(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("rmnet") ||
            lower.startsWith("ccmni") ||
            lower.startsWith("wwan") ||
            lower.startsWith("tun") ||
            lower.startsWith("tap") ||
            lower.startsWith("ppp") ||
            lower.startsWith("usb") ||
            lower.startsWith("bt-") ||
            lower == "bt-pan" ||
            lower.contains("bluetooth")
    }

    private fun isUsableIpv4(address: String): Boolean {
        if (address.startsWith("127.") || address.startsWith("169.254.") || address.startsWith("0.")) {
            return false
        }
        val parts = address.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() && part.all { it.isDigit() } && part.toIntOrNull() in 0..255
        }
    }
}
