package com.obot.app.api

import android.net.nsd.NsdManager
import android.os.Looper
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.InMemorySecretStore
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.PeripheralStatusSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class LanDiscoveryTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @After
    fun resetDiscovery() {
        OpenApiServiceHost.resetForTest()
    }
    private class RecordingRegistry : DiscoverableServiceRegistry {
        data class Registration(val instanceName: String, val type: String, val port: Int, val txt: Map<String, String>)

        val registrations = mutableListOf<Registration>()
        val events = mutableListOf<String>()

        override fun register(instanceName: String, serviceType: String, port: Int, txt: Map<String, String>) {
            events += "register:$instanceName"
            registrations += Registration(instanceName, serviceType, port, txt)
        }

        override fun unregister() {
            events += "unregister"
        }
    }

    private fun identity(
        name: String = "#01号机",
        link: String = LanDiscoveryTxt.LINK_USB_CDC,
        peripheral: String = "obot-8uNeAugj",
        minimalMode: Boolean = false,
    ) = DiscoveryIdentity(
        deviceId = "0123456789abcdef0123456789abcdef",
        deviceName = name,
        port = 8765,
        edition = LanDiscoveryTxt.EDITION_STANDALONE,
        minimalMode = minimalMode,
        peripheral = peripheral,
        link = link,
    )

    @Test
    fun `txt records carry device identity link and peripheral marker`() {
        val txt = LanDiscoveryTxt.txt(identity())
        assertEquals("0123456789abcdef0123456789abcdef", txt[LanDiscoveryTxt.KEY_DEVICE_ID])
        assertEquals("#01号机", txt[LanDiscoveryTxt.KEY_DEVICE_NAME])
        assertFalse("分组键已随 t0181 移除", txt.containsKey("device_group"))
        assertEquals("8765", txt[LanDiscoveryTxt.KEY_PORT])
        assertEquals(LanDiscoveryTxt.EDITION_STANDALONE, txt[LanDiscoveryTxt.KEY_EDITION])
        assertEquals("false", txt[LanDiscoveryTxt.KEY_MINIMAL_MODE])
        assertEquals(LanDiscoveryTxt.LINK_USB_CDC, txt[LanDiscoveryTxt.KEY_LINK])
        assertEquals("obot-8uNeAugj", txt[LanDiscoveryTxt.KEY_PERIPHERAL])
        assertEquals("true", LanDiscoveryTxt.txt(identity(minimalMode = true))[LanDiscoveryTxt.KEY_MINIMAL_MODE])

        val unbound = LanDiscoveryTxt.txt(identity(link = LanDiscoveryTxt.LINK_NONE, peripheral = LanDiscoveryTxt.PERIPHERAL_NONE))
        assertEquals(LanDiscoveryTxt.PERIPHERAL_NONE, unbound[LanDiscoveryTxt.KEY_PERIPHERAL])
        assertEquals(LanDiscoveryTxt.LINK_NONE, unbound[LanDiscoveryTxt.KEY_LINK])
    }

    @Test
    fun `instance name follows device name and falls back for blank`() {
        assertEquals("#01号机", LanDiscoveryTxt.instanceName("#01号机"))
        assertEquals("#01号机", LanDiscoveryTxt.instanceName("  #01号机  "))
        assertEquals("obot", LanDiscoveryTxt.instanceName("   "))
        assertEquals(LanDiscoveryTxt.SERVICE_TYPE, "_obot._tcp")
    }

    @Test
    fun `publisher registers while enabled and unregisters when disabled`() {
        val registry = RecordingRegistry()
        val publisher = LanDiscoveryPublisher(registry)
        publisher.sync(identity())
        assertTrue(publisher.isPublished())
        assertEquals(1, registry.registrations.size)
        assertEquals("#01号机", registry.registrations[0].instanceName)
        assertEquals("_obot._tcp", registry.registrations[0].type)
        assertEquals(8765, registry.registrations[0].port)

        publisher.sync(null)
        assertFalse(publisher.isPublished())
        assertEquals(listOf("register:#01号机", "unregister"), registry.events)

        // 重复关闭不得再次注销。
        publisher.sync(null)
        assertEquals(listOf("register:#01号机", "unregister"), registry.events)
    }

    @Test
    fun `rename and link change re-register while identical identity is deduplicated`() {
        val registry = RecordingRegistry()
        val publisher = LanDiscoveryPublisher(registry)
        publisher.sync(identity())
        publisher.sync(identity())
        assertEquals(1, registry.registrations.size)
        assertEquals(1, publisher.publishedGeneration())

        publisher.sync(identity(name = "#02号机"))
        assertEquals(2, registry.registrations.size)
        assertEquals("#02号机", registry.registrations.last().instanceName)
        assertEquals("unregister", registry.events[1])

        publisher.sync(identity(name = "#02号机", link = LanDiscoveryTxt.LINK_BLE_GATT, peripheral = "AA:BB:CC:DD:EE:FF"))
        assertEquals(3, registry.registrations.size)
        assertEquals(LanDiscoveryTxt.LINK_BLE_GATT, registry.registrations.last().txt[LanDiscoveryTxt.KEY_LINK])
        assertEquals("AA:BB:CC:DD:EE:FF", registry.registrations.last().txt[LanDiscoveryTxt.KEY_PERIPHERAL])

        publisher.stop()
        assertFalse(publisher.isPublished())
        assertEquals("unregister", registry.events.last())
    }

    @Test
    fun `peripheral identity prefers connected device then bonded fallback then none`() {
        val connected = com.obot.app.agent.PeripheralStatusSnapshot(
            connected = true,
            deviceAddress = "AA:BB:CC:DD:EE:FF",
            deviceName = "obot-CcNADXFr",
            transport = com.obot.app.bridge.ControlTransport.BLE_GATT,
        )
        assertEquals("obot-CcNADXFr", peripheralIdentityOf(connected) { "fallback" })
        assertEquals(LanDiscoveryTxt.LINK_BLE_GATT, peripheralLinkOf(connected))

        // board_id 优先于广播名与 MAC（USB 直连无广播名时亦可回读板号）。
        val usbBoard = connected.copy(deviceName = "", boardId = "obot-8uNeAugj")
        assertEquals("obot-8uNeAugj", peripheralIdentityOf(usbBoard) { "fallback" })
        val both = connected.copy(boardId = "obot-8uNeAugj")
        assertEquals("obot-8uNeAugj", peripheralIdentityOf(both) { "fallback" })

        // 已绑板号解析：快照身份命中候选优先于首个候选；无名候选由 MAC 派生。
        val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
        val devA = adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF")
        shadowOf(devA).setName("obot-CcNADXFr")
        val devB = adapter.getRemoteDevice("11:22:33:44:55:66")
        shadowOf(devB).setName("obot-00445566")
        val byAddress = com.obot.app.agent.PeripheralStatusSnapshot(
            connected = false,
            deviceAddress = "11:22:33:44:55:66",
        )
        assertEquals(
            "obot-00445566",
            com.obot.app.agent.resolveBondedBoardId(byAddress, listOf(devA, devB)),
        )
        assertEquals(
            "obot-CcNADXFr",
            com.obot.app.agent.resolveBondedBoardId(
                com.obot.app.agent.PeripheralStatusSnapshot(connected = false),
                listOf(devA, devB),
            ),
        )
        assertEquals("obot-kMMg8K2m", com.obot.app.agent.deriveBoardIdFromMac("AA:BB:CC:DD:EE:FF"))
        assertEquals("", com.obot.app.agent.deriveBoardIdFromMac(""))
        assertEquals("", com.obot.app.agent.deriveBoardIdFromMac("not-a-mac"))

        val addressOnly = connected.copy(deviceName = "")
        assertEquals("AA:BB:CC:DD:EE:FF", peripheralIdentityOf(addressOnly))
        assertEquals(
            "obot-00BONDED",
            peripheralIdentityOf(com.obot.app.agent.PeripheralStatusSnapshot()) { "obot-00BONDED" },
        )
        assertEquals(
            LanDiscoveryTxt.PERIPHERAL_NONE,
            peripheralIdentityOf(com.obot.app.agent.PeripheralStatusSnapshot()) { null },
        )
        assertEquals(
            LanDiscoveryTxt.LINK_USB_CDC,
            peripheralLinkOf(
                com.obot.app.agent.PeripheralStatusSnapshot(
                    connected = true,
                    transport = com.obot.app.bridge.ControlTransport.USB_CDC,
                ),
            ),
        )
        assertEquals(
            LanDiscoveryTxt.PERIPHERAL_NONE,
            peripheralIdentityOf(com.obot.app.agent.PeripheralStatusSnapshot()) { "" },
        )
    }

    @Test
    fun `instance name and txt values truncate by utf8 bytes at code point boundaries`() {
        // 40 个汉字 = 120 字节，必须按 63 字节（21 个汉字）截断且不留半个字符。
        val longName = "机".repeat(40)
        val instance = LanDiscoveryTxt.instanceName(longName)
        assertTrue(instance.toByteArray(Charsets.UTF_8).size <= 63)
        assertEquals("机".repeat(21), instance)

        // 4 字节 emoji 不得被截成半个。
        val mixed = LanDiscoveryTxt.truncateUtf8("a" + "😀".repeat(20), 63)
        assertEquals("a" + "😀".repeat(15), mixed)
        assertTrue(mixed.toByteArray(Charsets.UTF_8).size <= 63)
        assertFalse(mixed.contains("\uFFFD"))

        val longTxt = LanDiscoveryTxt.txt(
            identity(peripheral = "P".repeat(400)),
        )
        assertTrue(longTxt.getValue(LanDiscoveryTxt.KEY_PERIPHERAL).toByteArray(Charsets.UTF_8).size <= 255)
    }

    @Test
    fun `nsd registry surfaces registration failure and retries once`() {
        val states = mutableListOf<Pair<DiscoveryState, String?>>()
        val registry = NsdManagerRegistry(
            app,
            managerProvider = { null },
            onState = { state, detail -> states += state to detail },
            retryDelayMs = 0L,
        )
        registry.register("n", LanDiscoveryTxt.SERVICE_TYPE, 8765, emptyMap())
        org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        // 失败必须被上报（不得静默），并恰好重试一次。
        assertEquals(
            listOf(DiscoveryState.REGISTER_FAILED, DiscoveryState.REGISTER_FAILED),
            states.map { it.first },
        )
        assertTrue(states.first().second.orEmpty().contains("NsdManager"))
    }

    @Test
    fun `discovery controller registers refreshes on rename and unregisters on stop`() {
        val registry = RecordingRegistry()
        val store = discoveryStore(name = "A")
        var name = "A"
        val peripheralStates = MutableStateFlow(PeripheralStatusSnapshot())
        val controller = DiscoveryController(
            publisherFactory = { LanDiscoveryPublisher(registry) },
            identityProvider = { DiscoveryIdentity(deviceId = "id-1", deviceName = name, port = 8765) },
            peripheralStates = peripheralStates,
            scopeFactory = { CoroutineScope(SupervisorJob() + Dispatchers.Unconfined) },
        )

        controller.start(app, store)
        assertTrue(controller.isPublished())
        assertEquals("A", registry.registrations.last().instanceName)

        name = "B"
        controller.refresh(store)
        assertEquals("B", registry.registrations.last().instanceName)
        assertEquals(listOf("register:A", "unregister", "register:B"), registry.events)

        controller.stop()
        assertFalse(controller.isPublished())
        assertEquals("unregister", registry.events.last())

        // 停止后迟到的刷新/状态发射不得重新注册。
        val registrations = registry.registrations.size
        name = "C"
        controller.refresh(store)
        peripheralStates.value = PeripheralStatusSnapshot(connected = true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(registrations, registry.registrations.size)
        assertEquals("unregister", registry.events.last())
    }

    @Test
    fun `service host wiring registers on start refreshes after runtime rename and unregisters on stop`() {
        val registry = RecordingRegistry()
        val store = discoveryStore(name = "A")
        val controller = DiscoveryController(
            publisherFactory = { LanDiscoveryPublisher(registry) },
            identityProvider = { OpenApiServiceHost.discoveryIdentity(it) },
            peripheralStates = MutableStateFlow(PeripheralStatusSnapshot()),
            scopeFactory = { CoroutineScope(SupervisorJob() + Dispatchers.Unconfined) },
        )
        OpenApiServiceHost.discovery = controller

        controller.start(app, store)
        assertEquals("A", registry.registrations.last().instanceName)

        // 生产接线：PATCH /v1/device 落盘后必须触发一次广播重注册。
        val runtime = StandaloneOpenApiRuntime(app, store)
        assertNotNull(runtime.saveDeviceIdentity { it.withDeviceName("B") })
        assertEquals("B", registry.registrations.last().instanceName)
        assertFalse(registry.registrations.last().txt.containsKey("device_group"))

        OpenApiServiceHost.stop()
        assertFalse(controller.isPublished())
        assertEquals("unregister", registry.events.last())
    }

    @Test
    fun `service host sync starts discovery when enabled and stops it when disabled`() {
        val registry = RecordingRegistry()
        val controller = DiscoveryController(
            publisherFactory = { LanDiscoveryPublisher(registry) },
            identityProvider = { OpenApiServiceHost.discoveryIdentity(it) },
            peripheralStates = MutableStateFlow(PeripheralStatusSnapshot()),
            scopeFactory = { CoroutineScope(SupervisorJob() + Dispatchers.Unconfined) },
        )
        OpenApiServiceHost.discovery = controller
        OpenApiServiceHost.accessibilityBoundProbe = { true }
        val store = discoveryStore(name = "A")

        // 生产接线：开启 → sync 必须真正启动 mDNS 注册（删掉 sync 里的 startDiscovery 该用例即红）。
        assertTrue(OpenApiServiceHost.sync(app, store))
        assertTrue(controller.isPublished())
        assertEquals(listOf("register:A"), registry.events)

        // 关闭 → sync 必须停止监听并注销广播。
        store.saveConfig(store.loadConfig().copy(apiEnabled = false))
        assertFalse(OpenApiServiceHost.sync(app, store))
        assertFalse(controller.isPublished())
        assertEquals("unregister", registry.events.last())
        assertEquals(listOf("register:A", "unregister"), registry.events)
    }

    @Test
    fun `nsd unregister keeps listener when unregister throws and late registration is revoked`() {
        val states = mutableListOf<DiscoveryState>()
        val listeners = mutableListOf<NsdManager.RegistrationListener>()
        var unregisterAttempts = 0
        var shouldThrow = true
        val host = object : NsdRegistrationHost {
            override fun registerService(
                serviceInfo: android.net.nsd.NsdServiceInfo,
                protocolType: Int,
                listener: NsdManager.RegistrationListener,
            ) {
                listeners += listener
            }

            override fun unregisterService(listener: NsdManager.RegistrationListener) {
                unregisterAttempts++
                if (shouldThrow) throw IllegalArgumentException("listener not registered")
            }
        }
        val registry = NsdManagerRegistry(
            app,
            managerProvider = { host },
            onState = { state, _ -> states += state },
            retryDelayMs = 0L,
        )

        registry.register("n", LanDiscoveryTxt.SERVICE_TYPE, 8765, emptyMap())
        org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertEquals(1, listeners.size)
        // 开启后立即关闭：注册尚未进入待注销表时注销会抛异常，必须保留引用并重试一次。
        registry.unregister()
        org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertEquals("注销失败后必须补一次重试", 2, unregisterAttempts)
        assertTrue(states.contains(DiscoveryState.UNREGISTER_FAILED))

        // 迟到的注册成功必须立刻撤销，避免丢弃 listener 后广播无人回收。
        shouldThrow = false
        listeners.single().onServiceRegistered(android.net.nsd.NsdServiceInfo().apply { serviceName = "n" })
        assertEquals("迟到注册成功必须立即注销", 3, unregisterAttempts)
    }

    @Test
    fun `publisher drives mdns lifecycle by normalized ipv4 set across empty boot jitter ip change and same-ip reconnect`() {
        val registry = RecordingRegistry()
        val publisher = LanDiscoveryPublisher(registry)

        // 1) 无网启动 (∅)：不得注册，保持未发布。
        publisher.sync(identity(), emptySet())
        assertFalse(publisher.isPublished())
        assertTrue(registry.events.isEmpty())

        // 2) 延迟连上 Wi-Fi (∅ → {ip1})：触发首次注册。
        publisher.sync(identity(), setOf("192.168.31.10"))
        assertTrue(publisher.isPublished())
        assertEquals(listOf("register:#01号机"), registry.events)

        // 3) IPv6 SLAAC/路由抖动 ({ip1} → {ip1})：IPv4 集合未变，零注销零重注册。
        publisher.sync(identity(), setOf(" 192.168.31.10 "))
        assertEquals(1, registry.registrations.size)
        assertEquals(listOf("register:#01号机"), registry.events)

        // 4) 换 IP ({ip1} → {ip2})：必须先注销再重注册。
        publisher.sync(identity(), setOf("192.168.31.20"))
        assertEquals(listOf("register:#01号机", "unregister", "register:#01号机"), registry.events)

        // 5) 断网 ({ip2} → ∅)：注销并清空已发布态。
        publisher.sync(identity(), emptySet())
        assertFalse(publisher.isPublished())
        assertEquals(listOf("register:#01号机", "unregister", "register:#01号机", "unregister"), registry.events)

        // 6) 同 IP 断网重连 (∅ → {ip2})：必须重新发起注册。
        publisher.sync(identity(), setOf("192.168.31.20"))
        assertTrue(publisher.isPublished())
        assertEquals(
            listOf("register:#01号机", "unregister", "register:#01号机", "unregister", "register:#01号机"),
            registry.events,
        )
    }

    @Test
    fun `discovery controller clears published state on register failure so same ip refresh retries`() {
        val registry = RecordingRegistry()
        val store = discoveryStore(name = "A")
        val ips = mutableSetOf("192.168.31.10")
        val controller = DiscoveryController(
            publisherFactory = { LanDiscoveryPublisher(registry) },
            identityProvider = { OpenApiServiceHost.discoveryIdentity(it) },
            peripheralStates = MutableStateFlow(PeripheralStatusSnapshot()),
            scopeFactory = { CoroutineScope(SupervisorJob() + Dispatchers.Unconfined) },
            ipv4AddressesProvider = { ips.toSet() },
        )

        controller.start(app, store)
        assertTrue(controller.isPublished())
        assertEquals(1, registry.registrations.size)

        // 注册失败后，即使 IPv4 未变化，再次 refresh 也不得被旧签名卡死。
        controller.onRegistryState(DiscoveryState.REGISTER_FAILED, "mDNS 注册失败 errorCode=0")
        assertFalse(controller.isPublished())
        controller.refresh(store)
        assertEquals(2, registry.registrations.size)
        assertEquals("失败重注册前未发布则无需多余 unregister", listOf("register:A", "register:A"), registry.events)

        // 注册成功态回执后恢复去重，同 IP 刷新零重发。
        controller.onRegistryState(DiscoveryState.REGISTERED, null)
        assertTrue(controller.isPublished())
        controller.refresh(store)
        assertEquals(2, registry.registrations.size)
    }

    @Test
    fun `lan network monitor requests wifi or ethernet without validated capability and ignores late callbacks after stop`() {
        var registeredRequest: android.net.NetworkRequest? = null
        var registeredCallback: android.net.ConnectivityManager.NetworkCallback? = null
        var unregisteredCount = 0
        val registrar = object : NetworkCallbackRegistrar {
            override fun register(
                request: android.net.NetworkRequest,
                callback: android.net.ConnectivityManager.NetworkCallback,
            ) {
                registeredRequest = request
                registeredCallback = callback
            }

            override fun unregister(callback: android.net.ConnectivityManager.NetworkCallback) {
                if (callback === registeredCallback) unregisteredCount += 1
            }
        }
        var changes = 0
        val monitor = LanNetworkMonitor(
            context = app,
            registrarFactory = { registrar },
            onNetworkChanged = { changes += 1 },
        )

        monitor.start()
        val req = registeredRequest!!
        assertTrue(req.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI))
        assertTrue(req.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET))
        assertFalse(
            "纯内网无外网路由不得要求 VALIDATED",
            req.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        )
        assertFalse(
            "纯内网无外网路由不得要求 INTERNET",
            req.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET),
        )

        val network = org.robolectric.shadows.ShadowNetwork.newInstance(100)
        registeredCallback!!.onAvailable(network)
        registeredCallback!!.onLinkPropertiesChanged(network, android.net.LinkProperties())
        registeredCallback!!.onLost(network)
        assertEquals(3, changes)

        monitor.stop()
        assertEquals(1, unregisteredCount)
        // stop() 后迟到的回调必须被忽略。
        registeredCallback!!.onLinkPropertiesChanged(network, android.net.LinkProperties())
        assertEquals(3, changes)
    }

    @Test
    fun `service host wires network monitor to drive mdns lifecycle across wifi transitions and stop`() {
        val registry = RecordingRegistry()
        var currentIps = emptySet<String>()
        OpenApiServiceHost.lanIpv4Provider = { currentIps }
        val controller = DiscoveryController(
            publisherFactory = { LanDiscoveryPublisher(registry) },
            identityProvider = { OpenApiServiceHost.discoveryIdentity(it) },
            peripheralStates = MutableStateFlow(PeripheralStatusSnapshot()),
            scopeFactory = { CoroutineScope(SupervisorJob() + Dispatchers.Unconfined) },
            ipv4AddressesProvider = { OpenApiServiceHost.lanIpv4Provider() },
        )
        var callbackRef: android.net.ConnectivityManager.NetworkCallback? = null
        var unregistered = false
        val registrar = object : NetworkCallbackRegistrar {
            override fun register(
                request: android.net.NetworkRequest,
                callback: android.net.ConnectivityManager.NetworkCallback,
            ) {
                callbackRef = callback
            }

            override fun unregister(callback: android.net.ConnectivityManager.NetworkCallback) {
                if (callback === callbackRef) unregistered = true
            }
        }
        OpenApiServiceHost.networkMonitorFactory = { ctx, onChanged ->
            LanNetworkMonitor(ctx, registrarFactory = { registrar }, onNetworkChanged = onChanged)
        }
        OpenApiServiceHost.discovery = controller
        OpenApiServiceHost.accessibilityBoundProbe = { true }
        val store = discoveryStore(name = "A")

        // 无网开启监听：不得注册 mDNS。
        assertTrue(OpenApiServiceHost.sync(app, store))
        assertFalse(controller.isPublished())
        assertTrue(registry.events.isEmpty())
        assertNotNull(callbackRef)

        val network = org.robolectric.shadows.ShadowNetwork.newInstance(101)
        // 延迟获取 IP → 自动注册。
        currentIps = setOf("192.168.31.11")
        callbackRef!!.onLinkPropertiesChanged(network, android.net.LinkProperties())
        assertEquals(listOf("register:A"), registry.events)

        // 换 IP → 先注销再重注册。
        currentIps = setOf("192.168.31.22")
        callbackRef!!.onLinkPropertiesChanged(network, android.net.LinkProperties())
        assertEquals(listOf("register:A", "unregister", "register:A"), registry.events)

        // 断网 → 注销；随后同 IP 重连 → 再注册。
        currentIps = emptySet()
        callbackRef!!.onLost(network)
        assertFalse(controller.isPublished())
        currentIps = setOf("192.168.31.22")
        callbackRef!!.onAvailable(network)
        assertTrue(controller.isPublished())
        assertEquals(
            listOf("register:A", "unregister", "register:A", "unregister", "register:A"),
            registry.events,
        )

        // stop() 后注销网络回调且迟到回调不重注册。
        OpenApiServiceHost.stop()
        assertTrue(unregistered)
        assertFalse(controller.isPublished())
        val countAfterStop = registry.events.size
        currentIps = setOf("192.168.31.33")
        callbackRef!!.onLinkPropertiesChanged(network, android.net.LinkProperties())
        assertEquals(countAfterStop, registry.events.size)
    }

    @Test
    fun `lan network monitor registers and unregisters real connectivity manager callbacks`() {
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        val shadowCm = shadowOf(cm)
        val baseline = shadowCm.networkCallbacks.size
        var changes = 0
        val monitor = LanNetworkMonitor(app) { changes += 1 }

        monitor.start()
        val added = shadowCm.networkCallbacks.size - baseline
        assertEquals(1, added)
        val registered = shadowCm.networkCallbacks.last()
        val network = org.robolectric.shadows.ShadowNetwork.newInstance(102)
        registered.onAvailable(network)
        assertEquals(1, changes)

        monitor.stop()
        assertEquals(baseline, shadowCm.networkCallbacks.size)
        registered.onLinkPropertiesChanged(network, android.net.LinkProperties())
        assertEquals(1, changes)
    }

    @Test
    fun `nsd manager registry failure wired to discovery controller unlocks retry and cancels pending retry on network loss`() {
        val store = discoveryStore(name = "A")
        var currentIps = setOf("192.168.31.10")
        val registerCalls = mutableListOf<NsdManager.RegistrationListener>()
        var unregisterCalls = 0
        val host = object : NsdRegistrationHost {
            override fun registerService(
                serviceInfo: android.net.nsd.NsdServiceInfo,
                protocolType: Int,
                listener: NsdManager.RegistrationListener,
            ) {
                registerCalls += listener
            }

            override fun unregisterService(listener: NsdManager.RegistrationListener) {
                unregisterCalls += 1
            }
        }
        lateinit var controller: DiscoveryController
        controller = DiscoveryController(
            publisherFactory = { ctx ->
                LanDiscoveryPublisher(
                    NsdManagerRegistry(
                        ctx,
                        managerProvider = { host },
                        onState = { state, detail -> controller.onRegistryState(state, detail) },
                        retryDelayMs = 3_000L,
                    ),
                )
            },
            identityProvider = { OpenApiServiceHost.discoveryIdentity(it) },
            peripheralStates = MutableStateFlow(PeripheralStatusSnapshot()),
            scopeFactory = { CoroutineScope(SupervisorJob() + Dispatchers.Unconfined) },
            ipv4AddressesProvider = { currentIps },
        )

        controller.start(app, store)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, registerCalls.size)

        // 1) 系统回调 REGISTER_FAILED → 发布态清空，即使同 IP 刷新也必须能重新注册。
        registerCalls[0].onRegistrationFailed(android.net.nsd.NsdServiceInfo(), 0)
        assertFalse(controller.isPublished())
        controller.refresh(store)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, registerCalls.size)

        // 2) 再次失败后网络随即断开 (∅) → 必须注销以取消待执行的 3s 延迟重试。
        registerCalls[1].onRegistrationFailed(android.net.nsd.NsdServiceInfo(), 0)
        assertFalse(controller.isPublished())
        currentIps = emptySet()
        controller.refresh(store)
        shadowOf(Looper.getMainLooper()).idle()
        val unregBeforeDelay = unregisterCalls
        org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertEquals("断网清空后不得再触发延迟重试注册", 2, registerCalls.size)
        assertEquals(unregBeforeDelay, unregisterCalls)

        // 3) 再次上线注册成功 → 恢复去重，同 IP 刷新不再重注册。
        currentIps = setOf("192.168.31.10")
        controller.refresh(store)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(3, registerCalls.size)
        registerCalls[2].onServiceRegistered(android.net.nsd.NsdServiceInfo().apply { serviceName = "A" })
        assertTrue(controller.isPublished())
        controller.refresh(store)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(3, registerCalls.size)
    }

    @Test
    fun `service host does not start network monitor or discovery when accessibility is unbound`() {
        val registry = RecordingRegistry()
        OpenApiServiceHost.lanIpv4Provider = { setOf("192.168.31.50") }
        val controller = DiscoveryController(
            publisherFactory = { LanDiscoveryPublisher(registry) },
            identityProvider = { OpenApiServiceHost.discoveryIdentity(it) },
            peripheralStates = MutableStateFlow(PeripheralStatusSnapshot()),
            scopeFactory = { CoroutineScope(SupervisorJob() + Dispatchers.Unconfined) },
            ipv4AddressesProvider = { OpenApiServiceHost.lanIpv4Provider() },
        )
        var monitorRegistrations = 0
        val registrar = object : NetworkCallbackRegistrar {
            override fun register(
                request: android.net.NetworkRequest,
                callback: android.net.ConnectivityManager.NetworkCallback,
            ) {
                monitorRegistrations += 1
            }

            override fun unregister(callback: android.net.ConnectivityManager.NetworkCallback) = Unit
        }
        OpenApiServiceHost.networkMonitorFactory = { ctx, onChanged ->
            LanNetworkMonitor(ctx, registrarFactory = { registrar }, onNetworkChanged = onChanged)
        }
        OpenApiServiceHost.discovery = controller
        OpenApiServiceHost.accessibilityBoundProbe = { false }

        assertFalse(OpenApiServiceHost.sync(app, discoveryStore(name = "A")))
        assertEquals(0, monitorRegistrations)
        assertFalse(controller.isPublished())
        assertTrue(registry.events.isEmpty())
    }

    @Test
    fun `lan network monitor unregisters immediately when stopped concurrently during register`() {
        var unregistered = false
        lateinit var monitor: LanNetworkMonitor
        val registrar = object : NetworkCallbackRegistrar {
            override fun register(
                request: android.net.NetworkRequest,
                callback: android.net.ConnectivityManager.NetworkCallback,
            ) {
                // 模拟跨线程并发 stop() 发生在 reg.register 返回之前。
                monitor.stop()
            }

            override fun unregister(callback: android.net.ConnectivityManager.NetworkCallback) {
                unregistered = true
            }
        }
        monitor = LanNetworkMonitor(app, registrarFactory = { registrar }, onNetworkChanged = {})
        monitor.start()
        assertTrue("并发停用后必须在 register 返回后补齐 unregister", unregistered)
    }

    private fun discoveryStore(name: String): LocalAgentStore {
        val store = LocalAgentStore(app, InMemorySecretStore())
        store.saveConfig(
            AgentConfig(
                apiEnabled = true,
                apiPort = 8765,
                deviceId = "id-1",
                deviceName = name,
            ),
        )
        return store
    }
}
