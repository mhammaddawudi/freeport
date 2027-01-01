package io.github.mhammaddawudi.freeport

import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import android.app.Application
import io.github.mhammaddawudi.freeport.core.WarpEngine
import io.github.mhammaddawudi.freeport.core.CoreLog
import io.github.mhammaddawudi.freeport.core.CoreProvider
import io.github.mhammaddawudi.freeport.core.BackgroundScout
import io.github.mhammaddawudi.freeport.core.HttpEdgeBoard
import io.github.mhammaddawudi.freeport.core.NetworkKey
import io.github.mhammaddawudi.freeport.core.NoEdgeBoard
import io.github.mhammaddawudi.freeport.core.NoEndpointCache
import io.github.mhammaddawudi.freeport.core.PrefsEndpointCache
import io.github.mhammaddawudi.freeport.core.PsiphonDirect
import io.github.mhammaddawudi.freeport.core.PsiphonRelay
import io.github.mhammaddawudi.freeport.core.TorTunnel
import io.github.mhammaddawudi.freeport.core.Tuner
import io.github.mhammaddawudi.freeport.core.PrefsTuningStore
import io.github.mhammaddawudi.freeport.core.MemoryTuningStore
import io.github.mhammaddawudi.freeport.data.Protocol
import io.github.mhammaddawudi.freeport.core.SimulatedTrafficMeter
import io.github.mhammaddawudi.freeport.core.TrafficMeter
import io.github.mhammaddawudi.freeport.core.TunnelTraffic
import io.github.mhammaddawudi.freeport.core.UidTrafficMeter
import io.github.mhammaddawudi.freeport.data.SettingsRepository
import io.github.mhammaddawudi.freeport.vpn.HevTunBridge
import io.github.mhammaddawudi.freeport.vpn.ProxyOnlyBridge
import io.github.mhammaddawudi.freeport.vpn.TunBridge
import io.github.mhammaddawudi.freeport.vpn.VpnNotifications

class WarpApp : Application() {

    /**
     * Whether any screen of the app is on display.
     *
     * The core keeps its proxy and tunnel tasks alive even after its job is
     * cancelled, and only the process ending really clears them. So when a
     * session ends with nobody looking at the app, the process is allowed to
     * go — the next connection then starts from a clean core.
     */
    @Volatile
    var isUiVisible: Boolean = false
        private set

    lateinit var settings: SettingsRepository
        private set
    lateinit var engine: WarpEngine
        private set

    private val diagnosis by lazy {
        io.github.mhammaddawudi.freeport.diagnosis.Diagnosis(CoreProvider.core, java.io.File(filesDir, "identity"))
    }

    /** Test builds: the network test; only while disconnected, so it never touches a session. */
    fun runDiagnosis(): Boolean {
        if (!BuildConfig.DIAGNOSIS || engine.state.value != io.github.mhammaddawudi.freeport.core.ConnectionState.Idle) return false
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO + io.github.mhammaddawudi.freeport.core.CrashGuard.handler("diagnosis")).launch {
            diagnosis.run(settings.current())
        }
        return true
    }

    /** The user's own V2Ray subscriptions and configs (the Configs tab). */
    /** The app's own config pool, for the V2Ray tab's public page; null in the simulated build. */
    var publicPool: io.github.mhammaddawudi.freeport.core.ConfigsTunnel? = null
        private set

    /** Null in the simulated build. */
    var dnsTunnel: io.github.mhammaddawudi.freeport.core.dns.DnsTunnel? = null
        private set

    lateinit var dnsServers: io.github.mhammaddawudi.freeport.core.dns.DnsServers
        private set
    lateinit var subscriptions: io.github.mhammaddawudi.freeport.core.subs.Subscriptions
        private set
    lateinit var trafficMeter: TrafficMeter
        private set

    /** Serves the tunnel to devices on the same Wi-Fi while connected. */
    val lanShare = io.github.mhammaddawudi.freeport.core.LanShare()

    /**
     * Falls back to [ProxyOnlyBridge] when the tun2socks library is not in
     * the apk, so the app still runs — it just cannot capture the device.
     */
    val tunBridge: TunBridge by lazy {
        val hev = HevTunBridge(this)
        if (hev.isAvailable) hev else ProxyOnlyBridge
    }

    override fun attachBaseContext(base: android.content.Context) {
        io.github.mhammaddawudi.freeport.data.LegacyStorage.migrate(base)
        super.attachBaseContext(io.github.mhammaddawudi.freeport.data.Locales.wrap(base))
    }

    override fun onCreate() {
        super.onCreate()
        io.github.mhammaddawudi.freeport.core.CrashGuard.install(this)
        settings = SettingsRepository(this)
        subscriptions = io.github.mhammaddawudi.freeport.core.subs.Subscriptions(
            this,
            sessionPort = {
                (engine.state.value as? io.github.mhammaddawudi.freeport.core.ConnectionState.Connected)?.socksPort?.takeIf { it > 0 }
            },
        )
        dnsServers = io.github.mhammaddawudi.freeport.core.dns.DnsServers(this)
        val cache = if (CoreProvider.isNative) PrefsEndpointCache(this) else NoEndpointCache
        val relay = if (CoreProvider.isNative) PsiphonRelay(this) else null
        val board = if (CoreProvider.isNative && BuildConfig.EDGE_BOARD_URL.isNotBlank()) {
            HttpEdgeBoard(this, BuildConfig.EDGE_BOARD_URL)
        } else {
            NoEdgeBoard
        }
        engine = WarpEngine(
            this, settings, CoreProvider.core, cache, relay, board,
            networkOf = { NetworkKey.current(this) },
            online = { NetworkKey.isOnline(this) },
            traffic = TunnelTraffic(if (CoreProvider.isNative) UidTrafficMeter() else null),
            direct = if (CoreProvider.isNative) {
                mapOf(
                    Protocol.Psiphon to PsiphonDirect(this),
                    Protocol.Tor to TorTunnel(this),
                    Protocol.Dns to io.github.mhammaddawudi.freeport.core.dns.DnsTunnel(this, dnsServers).also { dnsTunnel = it },
                    Protocol.Configs to io.github.mhammaddawudi.freeport.core.ConfigsTunnel(this, BuildConfig.EDGE_BOARD_URL)
                        .also { publicPool = it },
                    Protocol.Mine to io.github.mhammaddawudi.freeport.core.subs.MyConfigsTunnel(subscriptions),
                )
            } else {
                emptyMap()
            },
            scout = if (CoreProvider.isNative) {
                BackgroundScout(CoreProvider.core, board, UidTrafficMeter())
            } else {
                null
            },
            tuner = Tuner(if (CoreProvider.isNative) PrefsTuningStore(this) else MemoryTuningStore()),
        )
        trafficMeter = if (CoreProvider.isNative) UidTrafficMeter() else SimulatedTrafficMeter()
        VpnNotifications.ensureChannel(this)
        registerActivityLifecycleCallbacks(
            object : android.app.Application.ActivityLifecycleCallbacks {
                private var started = 0
                override fun onActivityStarted(activity: android.app.Activity) {
                    started++
                    isUiVisible = true
                }

                override fun onActivityStopped(activity: android.app.Activity) {
                    started--
                    if (started <= 0) isUiVisible = false
                }

                override fun onActivityCreated(activity: android.app.Activity, state: android.os.Bundle?) = Unit
                override fun onActivityResumed(activity: android.app.Activity) = Unit
                override fun onActivityPaused(activity: android.app.Activity) = Unit
                override fun onActivitySaveInstanceState(activity: android.app.Activity, out: android.os.Bundle) = Unit
                override fun onActivityDestroyed(activity: android.app.Activity) = Unit
            },
        )
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO + io.github.mhammaddawudi.freeport.core.CrashGuard.handler("lan share")).launch {
            kotlinx.coroutines.flow.combine(engine.state, settings.settings) { state, chosen ->
                val connected = state as? io.github.mhammaddawudi.freeport.core.ConnectionState.Connected
                if (chosen.lanShare && connected != null) connected.socksPort.takeIf { it > 0 } ?: chosen.socksPort else 0
            }.distinctUntilChanged().collect { port -> if (port > 0) lanShare.start(port) else lanShare.stop() }
        }
        CoreLog.info("[*] Freeport ${BuildConfig.VERSION_NAME}${if (CoreProvider.isNative) "" else " · simulated core"}")
        io.github.mhammaddawudi.freeport.core.CrashGuard.reportLast(this)
        if (CoreProvider.isNative) subscriptions.startAutoUpdate()
        preparePool()
    }

    /**
     * A first V2Ray pool for this network in the background, so the tab lists
     * configs and the first connection starts from tested ones. Skipped while
     * a session is up: warming through it does the same, better.
     */
    fun preparePool() {
        val pool = publicPool ?: return
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO + io.github.mhammaddawudi.freeport.core.CrashGuard.handler("first pool")).launch {
            kotlinx.coroutines.delay(POOL_DELAY_MS)
            if (engine.state.value == io.github.mhammaddawudi.freeport.core.ConnectionState.Idle) pool.prepare()
        }
    }

    private companion object {
        /** Lets the app finish starting before the sieve takes the line. */
        const val POOL_DELAY_MS = 3_000L
    }
}
