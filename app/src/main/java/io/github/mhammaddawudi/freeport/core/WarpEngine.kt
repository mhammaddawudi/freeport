package io.github.mhammaddawudi.freeport.core

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.github.mhammaddawudi.freeport.data.WarpSettings
import io.github.mhammaddawudi.freeport.data.Protocol
import io.github.mhammaddawudi.freeport.data.IpVersion
import io.github.mhammaddawudi.freeport.data.SettingsRepository
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap

/** Whether device traffic is captured, or only the local proxy is up. */
enum class TunMode { FullDevice, ProxyOnly }

/**
 * A WireGuard tunnel that takes the device's packets itself: the tun carries
 * the tunnel's own addresses, and [attach] hands the core a descriptor it
 * then owns. No tun2socks and no second TCP stack in between.
 */
class PacketPath(val ipv4: String, val ipv6: String, val attach: (fd: Int) -> Boolean)

sealed interface ConnectionState {
    data object Idle : ConnectionState
    data class Preparing(val protocol: Protocol) : ConnectionState
    data class Scanning(val protocol: Protocol, val progress: ScanProgress) : ConnectionState
    data class Connecting(
        val protocol: Protocol,
        val endpoint: Endpoint?,
        /** Automatic chose [protocol]; the person selected Automatic. */
        val viaAuto: Boolean = false,
        /** The tunnel is up and the region-unlock exit is being set up behind it. */
        val relaying: Boolean = false,
    ) : ConnectionState
    data class Connected(
        /** The protocol carrying the session — never [Protocol.Auto]. */
        val protocol: Protocol,
        /** Null for a managed session, where the core picks the edge privately. */
        val endpoint: Endpoint?,
        val sinceMillis: Long,
        val mode: TunMode,
        /** Automatic chose [protocol]; the person selected Automatic. */
        val viaAuto: Boolean = false,
        /** Where this session's SOCKS5 proxy listens; may differ from the setting. */
        val socksPort: Int = 0,
        /** Traffic leaves through the Psiphon exit rather than Cloudflare's. */
        val relayed: Boolean = false,
        /** The country sites see, once looked up; null until then. */
        val exitCountry: String? = null,
    ) : ConnectionState
    data class Reconnecting(val protocol: Protocol, val attempt: Int, val reason: String) : ConnectionState
    data class Failed(val protocol: Protocol, val message: String) : ConnectionState
    data object Disconnecting : ConnectionState
}

/** A session is running — the button should offer to stop it. */
val ConnectionState.isEngaged: Boolean
    get() = this !is ConnectionState.Idle && this !is ConnectionState.Failed

val ConnectionState.isTransitioning: Boolean
    get() = this is ConnectionState.Preparing || this is ConnectionState.Scanning ||
        this is ConnectionState.Connecting || this is ConnectionState.Reconnecting ||
        this is ConnectionState.Disconnecting

/**
 * Drives one connection session: identity, route discovery, tunnel, and the
 * reconnect loop around them.
 *
 * The engine owns no Android surface. The VpnService passes itself in as the
 * [TunnelHost], and is told when the tunnel is up (so it can establish the
 * TUN interface) and when it is gone (so it can tear it down).
 *
 * Control calls are serialised through [control], so a double tap or a
 * protocol switch in the middle of a scan cannot leave two sessions alive.
 */
class WarpEngine(
    context: Context,
    private val settings: SettingsRepository,
    private val core: WarpCore,
    private val cache: EndpointCache = NoEndpointCache,
    private val relay: PsiphonRelay? = null,
    private val board: EdgeBoard = NoEdgeBoard,
    private val networkOf: () -> String = { NetworkKey.UNKNOWN },
    /** Whether the phone is on any network at all. */
    private val online: () -> Boolean = { true },
    private val scout: BackgroundScout? = null,
    private val traffic: TunnelTraffic = TunnelTraffic(null),
    /** Psiphon and Tor: tunnels of their own, outside Cloudflare. See [DirectTunnel]. */
    private val direct: Map<Protocol, DirectTunnel> = emptyMap(),
    private val log: CoreLog = CoreLog,
    private val tuner: Tuner = Tuner(MemoryTuningStore()),
) {

    interface TunnelHost {
        /**
         * The proxy at [WarpSettings.socksPort] is up. Capture traffic if
         * possible and say how. [mappedDns] asks for DNS to be answered
         * locally, so connections reach the proxy by name — needed by a proxy
         * that carries no UDP.
         */
        fun onTunnelUp(settings: WarpSettings, mappedDns: Boolean = false, packet: PacketPath? = null): TunMode

        /** The tunnel is gone. Must be safe to call when nothing is up. */
        fun onTunnelDown()

        /**
         * A fresh tunnel replaced the old one under a capture that is still
         * up: point the bridge at its proxy without rebuilding the interface,
         * so the phone never sees the VPN go down. Null when there is no
         * capture to keep, and the caller sets one up from scratch.
         */
        fun onTunnelSwapped(settings: WarpSettings, mappedDns: Boolean = false, packet: PacketPath? = null): TunMode? = null
    }

    private val identityDir = File(context.filesDir, "identity").apply { mkdirs() }

    init {
        // Where the core keeps the state of the Psiphon it starts itself for
        // a MASQUE handshake abroad (see NativeExit), and where that client is.
        core.setFixed("WARP_CONFIG", File(identityDir, "warp.toml").absolutePath)
        core.setFixed("WARP_NATIVE_LIB_DIR", context.applicationInfo.nativeLibraryDir)
        // The bundled client predates the CDN-fronted protocols the core
        // offers by default, and refuses the whole list. Fronting is not
        // needed here: Psiphon is dialled through a tunnel to Cloudflare.
        core.setFixed("WARP_PSIPHON_MODE", "direct")
    }

    /** The core's own way to the exit country failed this session; Psiphon carries it instead. */
    @Volatile private var nativeExitFailed = false
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CrashGuard.handler("engine") { error ->
            // A session that died of an exception would otherwise sit on its last state forever.
            if (_state.value.isTransitioning || _state.value is ConnectionState.Connected) {
                _state.value = ConnectionState.Failed(settings.current().protocol, error.message ?: error::class.java.simpleName)
            }
        },
    )
    private val control = Mutex()

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    /**
     * How each protocol answered on this network lately: the edge's round
     * trip in ms, or [NO_ANSWER]. Shown beside the protocols so a manual
     * choice can go to one that works here.
     */
    private val _reach = MutableStateFlow<Map<Protocol, Long>>(emptyMap())
    val reach: StateFlow<Map<Protocol, Long>> = _reach.asStateFlow()

    private val _probing = MutableStateFlow(false)
    val probing: StateFlow<Boolean> = _probing.asStateFlow()

    @Volatile private var reachNetwork = ""
    private var probeJob: Job? = null


    private val _identity = MutableStateFlow<Identity?>(null)
    val identity: StateFlow<Identity?> = _identity.asStateFlow()

    private val identities = ConcurrentHashMap<String, Identity>()

    private var session: Job? = null
    private var host: TunnelHost? = null

    /** The operator this attempt runs on; edges are remembered and shared per operator. */
    @Volatile private var network: String = NetworkKey.UNKNOWN

    /** Edges this session found useless; scans skip them. */
    private val slowEdges = ConcurrentHashMap.newKeySet<String>()

    /** What the current tunnel delivers, in KB/s; 0 while unmeasured. */
    @Volatile private var baseline = 0L

    /** One identity is opened at a time: they are sibling files the core writes on first use. */
    private val opening = Mutex()

    /** One tunnel at a time beside the session's: they share the second identity. */
    private val improving = Mutex()

    /**
     * Set while a slowed-down session is being replaced under a capture that
     * stays up: the person keeps seeing the session they had, timer and all.
     */
    @Volatile private var carryOver: CarryOver? = null

    /** When this session refreshed its tunnel, to keep that to a few times an hour. */
    private val refreshes = ArrayDeque<Long>()

    /** When this session reopened a dropped tunnel under its capture. */
    private val seamless = ArrayDeque<Long>()

    private data class CarryOver(val sinceMillis: Long)

    /** How long Automatic stays on Psiphon or Tor before looking at WARP again; doubles after each failed look. */
    @Volatile private var warpReturnMs = WARP_RETURN_MS

    /** Publishes [next], unless it is a step of a refresh the person should not see. */
    private fun show(next: ConnectionState) {
        if (carryOver != null && next.isTransitioning) return
        _state.value = next
    }


    fun connect(host: TunnelHost) {
        scope.launch {
            probeJob?.cancelAndJoin()
            control.withLock {
                if (session?.isActive == true) return@withLock
                this@WarpEngine.host = host
                session = scope.launch { runSession(host) }
            }
        }
    }

    /**
     * Shows each protocol's round trip on this network while nothing is
     * connected: at once from what was measured here before, then fresh,
     * each protocol by a scan, the way Automatic finds them. A scan
     * that runs out of time keeps the earlier figure; only a refusal with
     * nothing known shows as no answer.
     */
    fun probe() {
        if (session?.isActive == true || probeJob?.isActive == true) return
        probeJob = scope.launch {
            _probing.value = true
            try {
                network = networkOf()
                val base = settings.current()
                val tries = AUTO_CANDIDATES.associateWith { tuned(base.copy(protocol = it)) }
                val known = tries.mapValues { (_, chosen) -> knownEdges(chosen) }
                // Only scan round trips: measured entries saved by older builds hold
                // the first-byte time through the tunnel, seconds rather than a ping.
                tries.forEach { (protocol, chosen) ->
                    cache.pool(cacheKey(chosen)).filterNot { it.measured }.map { it.edge.endpoint.rttMs }
                        .filter { it > 0 }.minOrNull()?.let { noteReach(protocol, it) }
                }
                direct[Protocol.Configs]?.lastRttMs()?.let { noteReach(Protocol.Configs, it) }

                coroutineScope {
                    // HTTP/2 shows only once a real handshake answers: Cloudflare's
                    // TCP 443 accepts on networks that then drop the tunnel itself,
                    // so a TCP connect would show a ping for a protocol that never comes up.
                    val opened = tries.mapValues { (_, chosen) -> (identityFor(chosen) as? CoreResult.Ok)?.value }
                    suspend fun scanned(protocol: Protocol) {
                        val chosen = tries.getValue(protocol)
                        val identity = opened[protocol]
                        val rtt = identity?.let {
                            // A ping, not a search: what has not answered by now shows as such.
                            withTimeoutOrNull(PROBE_SCAN_MS) {
                                when (val result = core.scan(it, chosen, emptySet(), onRunnersUp = { found -> pool(chosen, found) }) {}) {
                                    is CoreResult.Ok -> result.value.rttMs
                                    is CoreResult.Err -> NO_ANSWER
                                }
                            } ?: NO_ANSWER
                        } ?: NO_ANSWER
                        when {
                            rtt > 0 -> noteReach(protocol, rtt)
                            known.getValue(protocol).isEmpty() -> noteReach(protocol, NO_ANSWER)
                        }
                    }
                    core.applyEnvironment(tries.getValue(Protocol.MasqueH2))
                    AUTO_CANDIDATES.forEach { protocol -> launch { scanned(protocol) } }
                }
            } finally {
                _probing.value = false
            }
        }
    }

    /** Edges this phone found for [settings] on this network, measured or not. */
    private fun knownEdges(settings: WarpSettings): List<Endpoint> =
        cache.pool(cacheKey(settings)).map { it.edge.endpoint }.filter { it.rttMs > 0 }

    private fun noteReach(protocol: Protocol, rttMs: Long) {
        val here = network
        val before = if (reachNetwork == here) _reach.value else emptyMap()
        reachNetwork = here
        _reach.value = before + (protocol to rttMs)
    }

    /** Stops the session and waits for the tunnel to close before [onStopped]. */
    fun disconnect(onStopped: () -> Unit = {}) {
        scope.launch {
            control.withLock { stopSession() }
            onStopped()
        }
    }

    /** Restarts with whatever the settings are now — used when the protocol changes mid-session. */
    fun reconnect() {
        scope.launch {
            control.withLock {
                val current = host ?: return@withLock
                if (session?.isActive != true) return@withLock
                log.info("[*] settings changed, reconnecting")
                // Not through Idle: the service reads Idle as the end and closes.
                // The new protocol shows at once; the old one closes behind it.
                stopSession(final = false, during = ConnectionState.Preparing(settings.current().protocol))
                session = scope.launch { runSession(current) }
            }
        }
    }

    /**
     * The phone moved to another network (Wi-Fi off, onto mobile data): a
     * UDP tunnel keeps sending from the old one and would sit dead until the
     * health check gave up on it, so the session starts over on the new one,
     * with that network's own edges and tuning. In any state: losing the old
     * network takes a session out of Connected before the new one is there,
     * and one waiting out its backoff should not wait on.
     */
    fun networkSwitched() {
        scope.launch {
            control.withLock {
                val current = host ?: return@withLock
                if (session?.isActive != true) return@withLock
                log.info("[*] the network changed; reconnecting on the new one")
                stopSession(final = false, during = ConnectionState.Preparing(settings.current().protocol))
                session = scope.launch { runSession(current) }
            }
        }
    }

    /** Ends the session; [final] says nothing follows, so the state goes to Idle. */
    private suspend fun stopSession(final: Boolean = true, during: ConnectionState = ConnectionState.Disconnecting) {
        val running = session
        if (running != null && running.isActive) {
            _state.value = during
            // The device leaves the tunnel now; the clients behind it close
            // in their own time, which can take seconds and nobody should wait on.
            host?.let { runCatching { it.onTunnelDown() } }
            running.cancelAndJoin()
            log.info("[*] disconnected")
        }
        session = null
        if (final) _state.value = ConnectionState.Idle
    }

    private suspend fun runSession(host: TunnelHost) {
        var attempt = 0
        var fallback = 0
        // Transports whose scan found nothing this session: not scanned again
        // until every one of them has had its turn.
        val unreachable = mutableSetOf<Protocol>()
        slowEdges.clear()
        carryOver = null
        nativeExitFailed = false
        refreshes.clear()
        seamless.clear()
        warpReturnMs = WARP_RETURN_MS
        try {
            while (true) {
                if (nextRoute == null) awaitNetwork()
                network = networkOf()
                val chosen = settings.current().let { if (nativeExitFailed) it.copy(nativeExit = false) else it }
                // After a few failures in a row, try another transport. A
                // network that blocks one of them usually still carries
                // another, and the person cannot be expected to know which.
                val current = if (fallback == 0) chosen else chosen.copy(protocol = alternatives(chosen.protocol)[fallback - 1])
                if (fallback > 0) {
                    log.info("[*] ${chosen.protocol.displayName} is not getting through, trying ${current.protocol.displayName}")
                }
                val outcome = takeNextRoute()?.let { hold(it, host) } ?: attemptOnce(current, host)
                if (outcome.refresh || nextRoute != null) {
                    log.info("[*] ${outcome.reason}")
                    continue
                }
                carryOver = null
                host.onTunnelDown()

                if (outcome.connectedForMs >= STABLE_MS) {
                    attempt = 0
                    fallback = 0
                }
                attempt++
                val scanFailed = outcome.reason.startsWith("scan:")
                if (scanFailed) unreachable += current.protocol
                if (scanFailed || attempt % ATTEMPTS_PER_TRANSPORT == 0) {
                    val order = listOf(chosen.protocol) + alternatives(chosen.protocol)
                    // The next transport not already found unreachable; when
                    // every one is, the whole round starts over.
                    val next = (1..order.size).map { (fallback + it) % order.size }
                        .firstOrNull { order[it] !in unreachable }
                    if (next == null) unreachable.clear()
                    fallback = next ?: ((fallback + 1) % order.size)
                }
                // Never give up on its own. A tunnel usually drops because the
                // screen went off, the network changed or coverage came back —
                // all of which fix themselves. The session ends when the user
                // ends it, not after three tries.
                val wait = (BACKOFF_MS * (1L shl (attempt - 1).coerceAtMost(6)))
                    .coerceAtMost(MAX_BACKOFF_MS)
                log.warn("[-] ${outcome.reason} — retrying in ${wait / 1000}s (attempt $attempt)")
                _state.value = ConnectionState.Reconnecting(current.protocol, attempt, outcome.reason)
                delay(wait)
            }
        } finally {
            withContext(NonCancellable) {
                host.onTunnelDown()
                takeNextRoute()?.let { finder.close(it) }
            }
        }
    }

    /** Searching with no network only teaches the caches that everything is dead. */
    private suspend fun awaitNetwork() {
        if (online()) return
        log.info("[*] no network; connecting as soon as there is one")
        _state.value = ConnectionState.Reconnecting(settings.current().protocol, 0, "no network")
        // Some phones hide the network from an app in the background, so not forever.
        withTimeoutOrNull(NETWORK_WAIT_MS) {
            while (!online()) delay(NETWORK_POLL_MS)
        }
    }

    /** Why an attempt ended, whether it ever came up, and for how long. */
    private data class Outcome(
        val reason: String,
        val connectedForMs: Long = 0,
        val connected: Boolean = false,
        /** Another tunnel replaces it under the same capture. */
        val refresh: Boolean = false,
    )

    /** [settings] with the obfuscation this network has carried fastest, when tuning is on. */
    private fun tuned(settings: WarpSettings): WarpSettings {
        if (!settings.autoTune || settings.protocol.noizeProfiles.isEmpty() || settings.protocol == Protocol.Auto) return settings
        val recipe = tuner.recipeFor(network, settings.protocol, settings.effectiveNoize)
        if (recipe != Recipe(settings.effectiveNoize)) log.info("[*] tuning: ${settings.protocol.displayName} with ${recipe.id} on this network")
        val split = recipe.fragment && !settings.fragmentEnabled
        return settings.copy(
            noize = recipe.noize,
            masqueMtu = recipe.masqueMtu,
            fragmentEnabled = settings.fragmentEnabled || recipe.fragment,
            // The tuner's split uses the size that carried best by day; one set by hand stays.
            fragmentSize = if (split) TUNED_FRAGMENT_SIZE else settings.fragmentSize,
            fragmentDelayMs = if (split) TUNED_FRAGMENT_DELAY_MS else settings.fragmentDelayMs,
        )
    }

    private fun recipeOf(settings: WarpSettings) = Recipe(settings.effectiveNoize, settings.masqueMtu, settings.fragmentEnabled)

    /** What the searches learn on the way, kept for the next connection. */
    private val findings = object : RouteFinder.Events {
        override suspend fun identity(settings: WarpSettings, spare: Boolean) = identityFor(settings, spare)

        override fun answered(settings: WarpSettings, endpoint: Endpoint) = noteReach(settings.protocol, endpoint.rttMs)

        override fun silent(settings: WarpSettings, message: String) {
            noteReach(settings.protocol, NO_ANSWER)
            // Counted against this recipe, so the tuner moves off one the network blocks.
            tuner.record(network, settings.protocol, recipeOf(settings), 0)
        }

        override fun foundMore(settings: WarpSettings, endpoints: List<Endpoint>) = pool(settings, endpoints)

        override fun failed(settings: WarpSettings, endpoint: Endpoint, failure: RouteFinder.Failure, reason: String) {
            if (cache.recall(cacheKey(settings))?.socket == endpoint.socket) cache.forget(cacheKey(settings))
            if (cache.recallAuto(network)?.second?.socket == endpoint.socket) cache.forgetAuto(network)
            if (failure != RouteFinder.Failure.Refused) tuner.record(network, settings.protocol, recipeOf(settings), 0)
            // An edge that refuses the tunnel or carries nothing will do so
            // again. One that was only slow to come up stays in the pool.
            if (failure != RouteFinder.Failure.NotUp) {
                slowEdges += endpoint.socket
                cache.dropFromPool(cacheKey(settings), endpoint.socket)
            }
            noteNativeExitFailed(settings)
        }
    }

    private val finder = RouteFinder(core, scope, findings, direct, log)

    private suspend fun attemptOnce(chosen: WarpSettings, host: TunnelHost): Outcome {
        clearGatewayCache()
        if (chosen.protocol == Protocol.Auto) return attemptAuto(chosen, host)
        val requested = tuned(chosen)
        val protocol = requested.protocol

        // Cancelling the core's job does not always bring its listener down
        // with it. Rather than fight a port that may never be released — and
        // hand the user a tunnel with nothing behind it — this session takes
        // the next free one and tells tun2socks to use that.
        val settings = withFreePort(requested)
        if (protocol.isDirect) return runDirect(settings, host)
        if (protocol == Protocol.Gool) return runManaged(settings, host)

        show(ConnectionState.Scanning(protocol, ScanProgress(ScanProgress.Phase.Probing)))
        log.info(
            "[*] ${protocol.displayName} · scan ${settings.scanMode.wire} · " +
                "noize ${settings.effectiveNoize.wire} · ipv${settings.ipVersion.wire}",
        )
        val free = settings.pinnedPeer.isBlank()
        val shared = sharedEdgesAsync(settings)
        val handoff = NativeExit.handoff(settings) != null
        val route = finder.find(
            RouteSearch(
                wanted = listOf(settings),
                known = if (free) knownFor(settings, emptyList()).map { settings to it } else emptyList(),
                alsoKnown = { if (free) knownFor(settings, shared.await()).map { settings to it } else emptyList() },
                excluded = { slowEdges.toSet() },
                limitMs = if (handoff) HANDOFF_LIMIT_MS else RouteSearch.PICKED_LIMIT_MS,
            ),
        ) ?: return Outcome("scan: no ${protocol.displayName} edge carried anything on this network")
        return hold(route, host)
    }

    /** This phone's own edges for [settings], measured ones first, then [shared]; the best few. */
    private fun knownFor(settings: WarpSettings, shared: List<SharedEdge>): List<Endpoint> =
        (listOfNotNull(cache.recall(cacheKey(settings))) + ranked(settings, shared).map { it.endpoint })
            .distinctBy { it.socket }
            .filter { it.socket !in slowEdges }
            .take(MAX_KNOWN_TRIES)

    /**
     * Opens whatever gets through first, whichever protocol that is.
     *
     * The edge that carried here last time and a scan of every protocol run
     * side by side, and Psiphon joins them when WARP is not up within seconds.
     * What the winner is worth is measured once the person is online; a
     * better way is then looked for beside it ([improve]).
     */
    private suspend fun attemptAuto(requested: WarpSettings, host: TunnelHost): Outcome {
        val base = withFreePort(requested)
        show(ConnectionState.Scanning(Protocol.Auto, ScanProgress(ScanProgress.Phase.Probing)))
        log.info("[*] automatic: every protocol at once, the first that carries wins")
        val fallback = cache.recallAutoFallback(network)
        if (fallback == Protocol.Gool) {
            log.info("[*] automatic: ${Protocol.Gool.displayName} carried best on this network last time, trying it first")
            openGool(base, GOOL_AGAIN_STARTUP_MS).route?.let { return hold(it, host) }
            cache.rememberAutoFallback(network, null)
        }

        val candidates = AUTO_CANDIDATES.associateWith { tuned(base.copy(protocol = it)) }
        val now = System.currentTimeMillis()
        val stalledAt = candidates.mapValues { (_, settings) -> cache.stalledAt(cacheKey(settings)) }
            .filterValues { StallMemory.isRecent(it, now) }
        val lastWin = cache.recallAuto(network)
            ?.takeIf { (protocol, edge) -> protocol in candidates && protocol !in stalledAt && edge.socket !in slowEdges }
        val shared = candidates.mapValues { (_, settings) -> sharedEdgesAsync(settings) }
        val psiphon = direct[Protocol.Psiphon]?.takeIf { it.isAvailable }
        (psiphon as? PsiphonDirect)?.country = ""
        val route = finder.find(
            RouteSearch(
                wanted = candidates.values.toList(),
                known = listOfNotNull(lastWin).map { (protocol, edge) -> candidates.getValue(protocol) to edge },
                alsoKnown = {
                    StallMemory.stalledLast(fastestKnown(candidates, shared.mapValues { it.value.await() }), stalledAt) { it.first }
                        .groupBy { (protocol, _) -> protocol.transport }
                        .flatMap { (_, edges) -> edges.take(MAX_KNOWN_TRIES) }
                        .map { (protocol, edge) -> candidates.getValue(protocol) to edge.endpoint }
                },
                standby = psiphon?.let { base.copy(protocol = Protocol.Psiphon) },
                // It carried here while WARP did not: no sense in waiting.
                standbyAfterMs = if (fallback == Protocol.Psiphon) 0 else STANDBY_AFTER_MS,
                standbyGraceMs = STANDBY_GRACE_MS,
                viaAuto = true,
                excluded = { slowEdges.toSet() },
            ),
        )
        if (route != null) return hold(route, host)

        // Warp in warp hides WireGuard inside WireGuard and often gets
        // through where both alone stall.
        val gool = openGool(base, MANAGED_STARTUP_MS)
        gool.route?.let { return hold(it, host) }
        log.warn("[-] ${gool.reason}")
        if (direct[Protocol.Tor]?.isAvailable == true) {
            log.info("[*] automatic: nothing else answered, trying ${Protocol.Tor.displayName}")
            return runDirect(base.copy(protocol = Protocol.Tor), host, viaAuto = true)
        }
        return Outcome("automatic: nothing answered on MASQUE, WireGuard, Psiphon or Tor")
    }

    /** Warp in warp for Automatic: run by the core on its own. */
    private suspend fun openGool(base: WarpSettings, startupMs: Long, portOffset: Int = 0): RouteFinder.Opened {
        val settings = tuned(base.copy(protocol = Protocol.Gool)).let {
            it.copy(socksPort = RouteFinder.freePort(it.socksPort + portOffset))
        }
        core.applyEnvironment(settings)
        log.info("[*] automatic: trying ${Protocol.Gool.displayName}")
        return finder.openManaged(settings, identityDir.absolutePath, startupMs, viaAuto = true)
            .also { if (it.route == null) noteNativeExitFailed(settings) }
    }

    /**
     * Known edges across protocols, by measured download, fastest first.
     * This phone's own last good edge per protocol counts too, after the
     * measured ones; TCP edges that do not even accept a connection are dropped.
     */
    private suspend fun fastestKnown(
        candidates: Map<Protocol, WarpSettings>,
        shared: Map<Protocol, List<SharedEdge>>,
    ): List<Pair<Protocol, SharedEdge>> {
        val measured = candidates.flatMap { (protocol, settings) ->
            ranked(settings, shared[protocol].orEmpty()).map { protocol to it }
        }.sortedByDescending { (_, edge) -> edge.kbps }
        val remembered = candidates.mapNotNull { (protocol, settings) ->
            cache.recall(cacheKey(settings))?.let { protocol to SharedEdge(it, 0) }
        }
        val known = (measured + remembered)
            .distinctBy { (protocol, edge) -> "${protocol.id}/${edge.endpoint.socket}" }
            .filter { (_, edge) -> edge.endpoint.socket !in slowEdges }
        val open = EdgeReach.reachable(known.filter { (protocol, _) -> protocol.isTcp }.map { it.second.endpoint })
            .map { it.socket }
            .toSet()
        return known.filter { (protocol, edge) -> !protocol.isTcp || edge.endpoint.socket in open }
    }

    /** Starts fetching the shared edges at once; the identity opens meanwhile. */
    private fun sharedEdgesAsync(settings: WarpSettings): Deferred<List<SharedEdge>> = scope.async {
        withTimeoutOrNull(SHARED_FETCH_MS) {
            board.fetch(settings.protocol, settings.ipVersion.wire, network)
        }.orEmpty()
    }

    /** After the core failed to reach the exit country by itself, the rest of the session uses Psiphon. */
    private fun noteNativeExitFailed(settings: WarpSettings) {
        if (!NativeExit.covers(settings) || nativeExitFailed) return
        nativeExitFailed = true
        log.warn("[-] ${settings.protocol.displayName} could not exit in ${settings.exitCountry} by itself; Psiphon carries the exit from here")
    }

    private suspend fun runManaged(settings: WarpSettings, host: TunnelHost): Outcome {
        show(ConnectionState.Connecting(settings.protocol, null))
        core.applyEnvironment(settings)
        log.info("[*] handing the double hop to the core")
        if (!core.awaitProxyClosed(settings, PORT_RELEASE_MS)) {
            log.warn("[-] the previous session is still holding 127.0.0.1:${settings.socksPort}")
        }
        val opened = finder.openManaged(settings, identityDir.absolutePath, MANAGED_STARTUP_MS, viaAuto = false)
        val route = opened.route
        if (route == null) {
            noteNativeExitFailed(settings)
            return Outcome(opened.reason)
        }
        return hold(route, host)
    }

    /** The region Psiphon is asked to leave from: the home screen's pick, when Psiphon was chosen by hand. */
    internal fun psiphonRegion(settings: WarpSettings, viaAuto: Boolean): String =
        if (!viaAuto && settings.protocol == Protocol.Psiphon && settings.regionUnlock) settings.exitCountry else ""

    /**
     * Runs Psiphon, Tor or a V2Ray config on its own: starts its client on
     * the session's port, hands the device to it, and watches it.
     */
    private suspend fun runDirect(settings: WarpSettings, host: TunnelHost, viaAuto: Boolean = false): Outcome {
        val protocol = settings.protocol
        // Psiphon chosen by hand leaves from the region picked on the home screen.
        (direct[protocol] as? PsiphonDirect)?.country = psiphonRegion(settings, viaAuto)
        core.applyEnvironment(settings)
        show(ConnectionState.Connecting(protocol, null, viaAuto))
        val startup = when (protocol) {
            Protocol.Tor -> TOR_STARTUP_MS
            Protocol.Configs -> CONFIGS_STARTUP_MS
            Protocol.Dns -> DNS_STARTUP_MS
            else -> PSIPHON_STARTUP_MS
        }
        val opened = finder.openDirect(settings, startup, directReachMs(protocol), viaAuto)
        return opened.route?.let { hold(it, host) } ?: Outcome(opened.reason)
    }

    /** The tunnel that takes over once the running one has ended; see [improve]. */
    @Volatile private var nextRoute: Route? = null

    private fun takeNextRoute(): Route? = nextRoute.also { nextRoute = null }

    /**
     * Puts the device on [route] until it ends, then closes it. When another
     * is ready to take over, the old one stays up until the device has moved.
     */
    private suspend fun hold(route: Route, host: TunnelHost): Outcome = try {
        if (route.tunnel != null) holdDirect(route, route.tunnel, host) else holdConnected(route, host)
    } finally {
        if (nextRoute != null) {
            scope.launch {
                delay(OLD_ROUTE_LINGER_MS)
                finder.close(route)
            }
        } else {
            withContext(NonCancellable) { finder.close(route) }
        }
    }

    private suspend fun holdDirect(route: Route, tunnel: DirectTunnel, host: TunnelHost): Outcome = coroutineScope {
        val settings = route.settings
        baseline = 0
        val carry = carryOver
        carryOver = null
        // Names are resolved at the far end: none of these carries UDP.
        val mode = carry?.let { host.onTunnelSwapped(settings, mappedDns = true) }
            ?: host.onTunnelUp(settings, mappedDns = true)
        val since = carry?.sinceMillis ?: System.currentTimeMillis()
        val connected = ConnectionState.Connected(settings.protocol, null, since, mode, route.viaAuto, settings.socksPort)
        _state.value = connected
        launch { reportExit(connected) }
        // The lists are far too heavy for a tunnel inside DNS.
        if (settings.protocol != Protocol.Configs && settings.protocol != Protocol.Dns) launch { warmConfigs(settings.socksPort) }
        log.good("[+] connected through ${tunnel.name}")
        log.info("[*] SOCKS5 listening on 127.0.0.1:${settings.socksPort}")
        if (route.viaAuto) {
            cache.rememberAutoFallback(network, settings.protocol)
            launch { returnToWarp(route) }
        }
        watchDirect(tunnel, settings, since).also { coroutineContext.cancelChildren() }
    }

    /**
     * Psiphon and Tor are the fallback, not the goal: WARP is looked for
     * beside them, and the session moves only once a WARP tunnel is up and
     * carries at least as much.
     */
    private suspend fun returnToWarp(route: Route) {
        delay(FIRST_WARP_LOOK_MS)
        baseline = ThroughputProbe.measure(route.settings.socksPort, JUDGE_BYTES, JUDGE_WINDOW_MS)?.kbps ?: 0
        while (true) {
            if (improve(route)) return
            delay(warpReturnMs)
            warpReturnMs = (warpReturnMs * 2).coerceAtMost(MAX_WARP_RETURN_MS)
        }
    }

    /**
     * GitHub, where the public V2Ray configs live, is filtered on many
     * networks: a session that is up fetches them, so the V2Ray protocol
     * has a fresh list to test when it is chosen.
     */
    private suspend fun warmConfigs(socksPort: Int) {
        delay(CONFIGS_WARM_DELAY_MS)
        while (true) {
            runCatching { direct[Protocol.Dns]?.warm(socksPort) }
            runCatching { direct[Protocol.Configs]?.warm(socksPort) }
            delay(CONFIGS_WARM_EVERY_MS)
        }
    }

    /** Watches a running Psiphon or Tor until it stops carrying traffic, or another tunnel is ready. */
    private suspend fun watchDirect(tunnel: DirectTunnel, settings: WarpSettings, since: Long): Outcome {
        var misses = 0
        var nextProbe = SystemClock.elapsedRealtime() + DIRECT_PROBE_MS
        while (true) {
            delay(POLL_MS)
            val heldMs = System.currentTimeMillis() - since
            nextRoute?.let { return movingTo(it, since) }
            if (tunnel.health == PsiphonRelay.Health.Stopped) {
                return Outcome("${tunnel.name} stopped", connectedForMs = heldMs, connected = true)
            }
            // DNS is slow enough to miss a test while still carrying; its client ends when no server answers any more.
            if (settings.protocol == Protocol.Dns || SystemClock.elapsedRealtime() < nextProbe) continue
            nextProbe = SystemClock.elapsedRealtime() + DIRECT_PROBE_MS
            // Traffic still arriving means it is alive; a test connection
            // under load could only time out and blame it.
            if (traffic.moved() || core.carries(settings.socksPort)) {
                misses = 0
                continue
            }
            misses++
            log.warn("[-] ${tunnel.name} did not carry a test connection ($misses/$DIRECT_MISSES)")
            if (misses >= DIRECT_MISSES) {
                return Outcome(
                    "${tunnel.name} stopped carrying traffic",
                    connectedForMs = heldMs,
                    connected = true,
                )
            }
        }
    }

    /** Ends the running session in favour of [next], which is already up. */
    private fun movingTo(next: Route, since: Long): Outcome {
        carryOver = CarryOver(since)
        val name = next.settings.protocol.displayName
        return Outcome(
            "moving to $name${next.endpoint?.let { " ${it.socket}" }.orEmpty()} under the same capture",
            connectedForMs = System.currentTimeMillis() - since,
            connected = true,
            refresh = true,
        )
    }

    /** Captures traffic into the open route and watches it until it ends. */
    private suspend fun holdConnected(route: Route, host: TunnelHost): Outcome = coroutineScope {
        val settings = route.settings
        val endpoint = route.endpoint
        val viaAuto = route.viaAuto
        val job = route.job ?: return@coroutineScope Outcome("the tunnel has no job")
        baseline = 0
        // It carried real data, so it is worth coming back to even if
        // Psiphon does not come up behind it.
        if (endpoint != null) {
            remember(settings, endpoint, viaAuto)
            warpReturnMs = WARP_RETURN_MS
        } else if (viaAuto) {
            cache.rememberAutoFallback(network, settings.protocol)
        }
        val relayPort = when (val relay = startRelay(settings, endpoint, viaAuto)) {
            is RelayStart.Off -> null
            is RelayStart.Up -> relay.port
            is RelayStart.Failed -> return@coroutineScope Outcome(relay.reason, connected = true)
        }
        try {
            val carried = if (relayPort != null) settings.copy(socksPort = relayPort) else settings
            val packet = route.identity?.takeIf { relayPort == null && CorePayloads.packetMode(settings) }
                ?.let { identity -> PacketPath(identity.ipv4, identity.ipv6) { fd -> core.attachTun(job, fd) } }
            val carry = carryOver
            carryOver = null
            val mode = carry?.let { host.onTunnelSwapped(carried, mappedDns = relayPort != null, packet) }
                ?: host.onTunnelUp(carried, mappedDns = relayPort != null, packet)
            val since = carry?.sinceMillis ?: System.currentTimeMillis()
            val startedAt = SystemClock.elapsedRealtime()
            val connected = ConnectionState.Connected(
                settings.protocol, endpoint, since, mode, viaAuto, carried.socksPort, relayed = relayPort != null,
            )
            _state.value = connected
            launch { reportExit(connected) }
            launch { warmConfigs(carried.socksPort) }
            // Speed is measured with the person already online: waiting for
            // it was most of what made connecting slow.
            val movable = relayPort == null && canMove(settings)
            launch {
                settle(route)
                if (movable) improveWhileSlow(route)
            }
            if (endpoint != null && settings.pinnedPeer.isBlank() && scout != null) launch { runScout(scout, route, movable) }

            log.good("[+] connected${endpoint?.let { " via ${it.socket}" } ?: ""}")
            log.info("[*] SOCKS5 listening on 127.0.0.1:${carried.socksPort}")
            if (settings.httpProxyEnabled) log.info("[*] HTTP CONNECT on 127.0.0.1:${settings.httpProxyPort}")
            if (mode == TunMode.ProxyOnly && !settings.proxyOnly) {
                log.warn("[-] no tun bridge packaged: device traffic is not captured, point apps at the proxy")
            }

            val health = SessionHealth(
                tunnelPort = settings.socksPort,
                relayPort = relayPort,
                relay = relay,
                restartRelay = { country ->
                    // start() answers null once Psiphon is up again.
                    relay?.start(settings.socksPort, relayPort ?: 0, country, RELAY_STARTUP_MS)
                        ?: if (relay == null) "this build has no psiphon client" else null
                },
                carries = core::carries,
                moving = traffic::moved,
                onUnlockDown = {
                    _state.value = ConnectionState.Connecting(settings.protocol, endpoint, viaAuto, relaying = true)
                },
                onUnlockBack = {
                    // The same session as before, uptime and all; the exit may have moved.
                    _state.value = connected
                    launch { reportExit(connected) }
                },
                log = log,
            )
            var guard: SpeedGuard? = null
            var rescue: Job? = null
            var crawling: String? = null
            var polls = 0L
            while (true) {
                delay(POLL_MS)
                nextRoute?.let {
                    coroutineContext.cancelChildren()
                    return@coroutineScope movingTo(it, since)
                }
                val polled = core.pollJob(job)
                // Only a measured edge on the tunnel's own exit can be judged; an
                // unlocked session would have to bring Psiphon up again as well.
                if (guard == null && endpoint != null && relayPort == null && baseline > 0 && settings.pinnedPeer.isBlank()) {
                    guard = SpeedGuard(
                        baseline,
                        now = SystemClock::elapsedRealtime,
                        graceMs = if (settings.protocol.warmsUp) SpeedGuard.WARMUP_GRACE_MS else SpeedGuard.GRACE_MS,
                    )
                }
                if (guard != null && polled !is JobState.Done) {
                    traffic.rxBytes()?.let(guard::feed)
                    // A line a minute while in use, so a copied log shows how
                    // the session ran when someone says it stalled.
                    if (++polls % SPEED_LOG_POLLS == 0L) {
                        guard.averageKbps()?.takeIf { it >= SpeedGuard.IN_USE_KBPS }?.let { average ->
                            log.info("[*] session: $average KB/s on average, bursts up to ${guard.bestBurstKbps()} KB/s")
                        }
                    }
                    if (rescue?.isActive != true) slowedDown(guard, settings, endpoint)?.let { kbps ->
                        // Slow, but working: what replaces it is found and
                        // opened first. Only a session that all but stands
                        // still is worth interrupting for a fresh tunnel.
                        rescue = launch {
                            val moved = movable && improve(route)
                            if (!moved && kbps < StallMemory.STALL_KBPS) crawling = "the session slowed to $kbps KB/s; refreshing the tunnel"
                        }
                    }
                }
                crawling?.let { reason ->
                    carryOver = CarryOver(since)
                    coroutineContext.cancelChildren()
                    return@coroutineScope Outcome(
                        reason,
                        connectedForMs = System.currentTimeMillis() - since,
                        connected = true,
                        refresh = true,
                    )
                }
                val unhealthy = if (polled is JobState.Done) null else health.check()
                if (polled is JobState.Done || unhealthy != null) {
                    val reason = when {
                        polled is JobState.Done ->
                            polled.detail.takeIf { it.isNotEmpty() && it != "closed" } ?: "the core closed the tunnel"
                        else -> unhealthy ?: "the session stopped"
                    }
                    // This tunnel's own time, not the session's, which may have been through several.
                    val heldMs = SystemClock.elapsedRealtime() - startedAt
                    // An edge whose tunnel dies within seconds is not one to
                    // hurry back to, and Automatic tries the other protocols
                    // first for a while instead of opening it again and again.
                    val tunnelDied = polled is JobState.Done || unhealthy == SessionHealth.TUNNEL_STOPPED
                    if (endpoint != null && heldMs < STABLE_MS && tunnelDied) {
                        forget(settings, viaAuto)
                        cache.dropFromPool(cacheKey(settings), endpoint.socket)
                        slowEdges += endpoint.socket
                        if (viaAuto) cache.markStalled(cacheKey(settings), System.currentTimeMillis())
                        log.warn("[-] ${settings.protocol.displayName} dropped ${heldMs / 1000}s in; trying others first")
                    }
                    // A session that dropped (the operator reset the flow, the
                    // phone changed cells) is reopened under the capture that
                    // stays up: apps keep the VPN and the person never sees it
                    // go. A few times only, so a network that is really gone
                    // still ends the capture.
                    val seamless = seamlessAllowed()
                    if (seamless) {
                        log.info("[*] the tunnel dropped after ${heldMs / 1000}s ($reason); reopening it under the same capture")
                        carryOver = CarryOver(since)
                    }
                    coroutineContext.cancelChildren()
                    return@coroutineScope Outcome(reason, connectedForMs = heldMs, connected = true, refresh = seamless)
                }
            }
            @Suppress("UNREACHABLE_CODE")
            Outcome("unreachable")
        } finally {
            if (relayPort != null) withContext(NonCancellable) { relay?.stop() }
        }
    }

    /** Whether a session may be moved to another tunnel: one with a fixed port or peer may not. */
    private fun canMove(settings: WarpSettings): Boolean =
        !settings.proxyOnly && !settings.httpProxyEnabled && settings.pinnedPeer.isBlank() && !settings.regionUnlock

    /**
     * Measures what the edge really delivers and keeps it, on this phone and
     * for others on the same operator. The person's own traffic beside the
     * test counts towards the speed.
     */
    private suspend fun settle(route: Route) {
        val settings = route.settings
        val endpoint = route.endpoint
        delay(SETTLE_MS)
        val before = traffic.rxBytes()
        val started = SystemClock.elapsedRealtime()
        val measured = ThroughputProbe.measure(settings.socksPort, JUDGE_BYTES, JUDGE_WINDOW_MS)
        val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1)
        val received = before?.let { from -> traffic.rxBytes()?.let { (it - from) * 1000 / elapsed / 1024 } } ?: 0
        val kbps = maxOf(measured?.kbps ?: 0, received)
        log.info("[*] ${endpoint?.socket ?: settings.protocol.displayName} delivers $kbps KB/s${measured?.let { ", first byte in ${it.firstByteMs}ms" }.orEmpty()}")
        // At least 1: measured, and as slow as it gets.
        baseline = kbps.coerceAtLeast(1)
        if (endpoint == null || measured == null) return
        tuner.record(network, settings.protocol, recipeOf(settings), kbps)
        if (settings.pinnedPeer.isNotBlank()) return
        val shared = network
        val key = cacheKey(settings)
        val up = ThroughputProbe.upload(settings.socksPort, UPLOAD_BYTES) ?: 0
        if (up > 0) log.info("[*] ${endpoint.socket} uploads $up KB/s")
        // The pool keeps the edge's handshake round trip: the first byte also
        // pays for TLS through the tunnel and would show as a ping of seconds.
        if (kbps >= SLOW_KBPS) cache.addToPool(key, listOf(SharedEdge(endpoint, kbps, up)))
        // Through the tunnel: the board is usually blocked on the open network.
        // Its lists are per address family, and an IPv6 edge found beside IPv4 ones fits neither.
        if (endpoint.ip.contains(':') && settings.ipVersion == IpVersion.V4) return
        val tested = endpoint.copy(rttMs = measured.firstByteMs)
        board.report(settings.protocol, settings.ipVersion.wire, shared, SharedEdge(tested, kbps, up), settings.socksPort)
        board.fetch(settings.protocol, settings.ipVersion.wire, shared, settings.socksPort)
    }

    /** Looks for a better way a few times while the session is too slow for video. */
    private suspend fun improveWhileSlow(route: Route) {
        repeat(IMPROVE_ROUNDS) {
            if (baseline >= SLOW_KBPS || improve(route)) return
            delay(IMPROVE_EVERY_MS)
        }
    }

    /**
     * Opens another tunnel beside the running one and, if it carries clearly
     * more, leaves it in [nextRoute] for the session to move to. The person
     * stays online throughout. [only] tries that one edge instead of looking.
     */
    private suspend fun improve(route: Route, only: Pair<WarpSettings, Endpoint>? = null): Boolean = improving.withLock {
        if (nextRoute != null || !seamlessLeft()) return@withLock false
        val base = settings.current().copy(socksPort = route.settings.socksPort)
        val wanted = when {
            only != null -> listOf(only.first.copy(socksPort = base.socksPort))
            route.viaAuto -> AUTO_CANDIDATES.map { tuned(base.copy(protocol = it)) }
            else -> listOf(route.settings)
        }
        if (only == null) log.info("[*] looking for a faster way beside this session ($baseline KB/s)")
        val here = setOfNotNull(route.endpoint?.socket)
        val known = only?.let { listOf(wanted.first() to it.second) }
            ?: wanted.flatMap { candidate ->
                ranked(candidate, emptyList()).map { it.endpoint }.filter { it.socket !in slowEdges + here }.take(1).map { candidate to it }
            }
        val found = finder.find(
            RouteSearch(
                wanted = wanted,
                known = known,
                scan = only == null,
                viaAuto = route.viaAuto,
                spare = !route.spare,
                excluded = { slowEdges + here },
                limitMs = IMPROVE_LIMIT_MS,
            ),
        )
        if (found != null && takeIfFaster(found, route)) return@withLock true
        // Its hops are WireGuard's own identity, so not beside a WireGuard session.
        if (only != null || !route.viaAuto || route.settings.protocol.transport == "wg") return@withLock false
        val gool = openGool(base, GOOL_AGAIN_STARTUP_MS, GOOL_PORT_OFFSET).route
        // The running tunnel reads some switches again when it reconnects.
        core.applyEnvironment(route.settings)
        gool != null && takeIfFaster(gool, route)
    }

    /** Measures [found] and leaves it in [nextRoute] when it is worth the move; closes it otherwise. */
    private suspend fun takeIfFaster(found: Route, current: Route): Boolean {
        var kept = false
        try {
            val kbps = ThroughputProbe.measure(found.settings.socksPort, JUDGE_BYTES, JUDGE_WINDOW_MS)?.kbps ?: 0
            val name = "${found.settings.protocol.displayName}${found.endpoint?.let { " ${it.socket}" }.orEmpty()}"
            log.info("[*] $name carries $kbps KB/s beside this session's $baseline KB/s")
            if (!worthMoving(baseline, kbps, outside = current.tunnel != null)) return false
            awaitPause()
            if (!seamlessAllowed()) return false
            nextRoute = found
            kept = true
            return true
        } finally {
            if (!kept) withContext(NonCancellable) { finder.close(found) }
        }
    }

    /** Waits a little for a moment without a download, so the move does not cut a video. */
    private suspend fun awaitPause() {
        withTimeoutOrNull(PAUSE_WAIT_MS) {
            var before = traffic.rxBytes() ?: return@withTimeoutOrNull
            while (true) {
                delay(PAUSE_SAMPLE_MS)
                val now = traffic.rxBytes() ?: return@withTimeoutOrNull
                if (now - before < PAUSE_BYTES) return@withTimeoutOrNull
                before = now
            }
        }
    }

    /**
     * Tests other edges now and then, for the next connection; one that
     * carries far more than this session is moved to.
     */
    private suspend fun runScout(scout: BackgroundScout, route: Route, movable: Boolean) = coroutineScope {
        val endpoint = route.endpoint ?: return@coroutineScope
        scout.watch(
            route.settings, endpoint, network,
            lock = improving,
            identityOf = { identityFor(it, spare = !route.spare).valueOrNull() },
            avoid = { slowEdges.toSet() },
            pool = { tested -> cache.pool(cacheKey(tested)) },
            onMeasured = { tested, edge ->
                val key = cacheKey(tested)
                if (edge.kbps > 0) tuner.record(network, tested.protocol, recipeOf(tested), edge.kbps)
                // Automatic should be on the best route at this hour,
                // not the first that was good enough.
                val current = baseline
                if (movable && route.viaAuto && current > 0 && edge.kbps >= SWAP_MIN_KBPS && edge.kbps >= current * 2 + SWAP_MARGIN_KBPS) {
                    launch { improve(route, only = tested to edge.endpoint) }
                }
                if (edge.kbps >= SLOW_KBPS) {
                    cache.addToPool(key, listOf(edge))
                    log.good(
                        "[+] scout: ${tested.protocol.displayName} ${edge.endpoint.socket} joins the pool " +
                            "(${edge.kbps} KB/s, ${cache.pool(key).count { it.measured }} measured)",
                    )
                } else {
                    cache.dropFromPool(key, edge.endpoint.socket)
                }
            },
            onFound = { tested, found -> pool(tested, found) },
        )
    }

    private fun seamlessLeft(): Boolean {
        val now = SystemClock.elapsedRealtime()
        while (seamless.isNotEmpty() && now - seamless.first() > SEAMLESS_WINDOW_MS) seamless.removeFirst()
        return seamless.size < MAX_SEAMLESS
    }

    /** Whether the tunnel may be replaced under its capture again; counts it when it may. */
    @Synchronized
    private fun seamlessAllowed(): Boolean {
        if (!seamlessLeft()) return false
        seamless.addLast(SystemClock.elapsedRealtime())
        return true
    }

    /**
     * Asks the guard whether the session looks slow and, if so, confirms it
     * with a short download. The tunnel's own receive counter is read across
     * the download, so the person's traffic running beside it counts towards
     * the speed rather than against it. Returns the speed when it is slow, or null.
     */
    private suspend fun slowedDown(guard: SpeedGuard, settings: WarpSettings, endpoint: Endpoint?): Long? {
        if (!guard.suspicious()) return null
        val now = SystemClock.elapsedRealtime()
        while (refreshes.isNotEmpty() && now - refreshes.first() > REFRESH_WINDOW_MS) refreshes.removeFirst()
        if (refreshes.size >= MAX_REFRESHES) return null
        val before = traffic.rxBytes() ?: return null
        val started = SystemClock.elapsedRealtime()
        ThroughputProbe.measure(settings.socksPort, GUARD_BYTES, GUARD_WINDOW_MS)
        val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1)
        val after = traffic.rxBytes() ?: return null
        val kbps = (after - before) * 1000 / elapsed / 1024
        if (!guard.confirms(kbps)) {
            log.info("[*] speed check: $kbps KB/s, still fine")
            return null
        }
        refreshes.addLast(SystemClock.elapsedRealtime())
        log.warn("[-] the session slowed to $kbps KB/s (it started at $baseline KB/s)")
        // What it carries under real use, not the fresh burst it opened with:
        // a WireGuard that is throttled after minutes should rank that way.
        baseline = kbps.coerceAtLeast(1)
        tuner.record(network, settings.protocol, recipeOf(settings), baseline)
        // A WireGuard slowdown is refreshed in place, never held against the
        // protocol: automatic would otherwise leave the one that works best.
        if (kbps < StallMemory.STALL_KBPS && !settings.protocol.warmsUp) {
            cache.markStalled(cacheKey(settings), System.currentTimeMillis())
            // Its connect-time speed was not what it delivers under video;
            // left in the pool, that figure would put it back on top.
            endpoint?.let {
                cache.dropFromPool(cacheKey(settings), it.socket)
                slowEdges += it.socket
            }
            log.warn("[-] ${settings.protocol.displayName} stalled on this network; automatic prefers another protocol here for a while")
        }
        return kbps
    }

    private fun cacheKey(settings: WarpSettings): String =
        "$network.${PrefsEndpointCache.keyOf(settings.protocol, settings.ipVersion.wire)}"

    /** Keeps a scan's runners-up as candidates for the scout to measure. */
    private fun pool(settings: WarpSettings, found: List<Endpoint>) {
        if (settings.pinnedPeer.isNotBlank() || found.isEmpty()) return
        val key = cacheKey(settings)
        cache.addToPool(key, found.map { SharedEdge(it, 0) })
        log.info("[*] ${found.size} more ${settings.protocol.displayName} edge(s) kept for later (${cache.pool(key).size} in the pool)")
    }

    /**
     * Every edge known to carry video for [settings]: this phone's own
     * measurements and the shared board, fastest download first. An edge
     * measured here, on this operator, is worth more than one measured
     * anywhere, so the board's figures are discounted by [BOARD_HANDICAP].
     */
    private fun ranked(settings: WarpSettings, shared: List<SharedEdge>): List<SharedEdge> {
        val own = cache.pool(cacheKey(settings)).filter { it.measured && it.edge.kbps >= SLOW_KBPS }.map { it.edge }
        val ownSockets = own.map { it.endpoint.socket }.toSet()
        val board = shared.filter { it.kbps >= SLOW_KBPS && it.endpoint.socket !in ownSockets }
        return (own.map { it to it.kbps } + board.map { it to it.kbps * 100 / BOARD_HANDICAP })
            .sortedByDescending { it.second }
            .map { it.first }
    }

    private sealed interface RelayStart {
        data object Off : RelayStart
        data class Up(val port: Int) : RelayStart
        data class Failed(val reason: String) : RelayStart
    }

    /**
     * Starts Psiphon behind the tunnel when region unlock is on. Fails
     * closed: with region unlock on, a Psiphon that does not come up ends the
     * attempt rather than letting traffic leave from Cloudflare's exit, which
     * sites see as Iran.
     */
    private suspend fun startRelay(settings: WarpSettings, endpoint: Endpoint?, viaAuto: Boolean): RelayStart {
        if (!settings.regionUnlock) return RelayStart.Off
        if (NativeExit.covers(settings)) {
            log.info("[*] the tunnel itself exits in ${settings.exitCountry}; no relay behind it")
            return RelayStart.Off
        }
        val relay = relay ?: return RelayStart.Failed("region unlock is on, but this build has no psiphon client")
        if (!relay.isAvailable) return RelayStart.Failed("region unlock is on, but this build has no psiphon client")
        show(ConnectionState.Connecting(settings.protocol, endpoint, viaAuto, relaying = true))
        val port = freePortFrom(settings.socksPort + RELAY_PORT_OFFSET)
        val failure = relay.start(settings.socksPort, port, settings.exitCountry, RELAY_STARTUP_MS)
            ?: return RelayStart.Up(port)
        relay.stop()
        return RelayStart.Failed("region unlock did not come up: $failure")
    }

    /** Looks up the exit country and adds it to the state, if the session is still the same one. */
    private suspend fun reportExit(connected: ConnectionState.Connected) {
        val country = ExitLocator.country(connected.socksPort) ?: return
        log.info("[*] exit country: $country${if (connected.relayed) " (region unlock)" else ""}")
        val current = _state.value
        if (current is ConnectionState.Connected && current.sinceMillis == connected.sinceMillis) {
            _state.value = current.copy(exitCountry = country)
        }
    }

    private fun freePortFrom(start: Int): Int {
        val loopback = InetAddress.getByName("127.0.0.1")
        return (start..start + 40).firstOrNull { port ->
            runCatching { ServerSocket(port, 1, loopback).close() }.isSuccess
        } ?: start
    }

    private fun remember(settings: WarpSettings, endpoint: Endpoint, viaAuto: Boolean) {
        if (settings.pinnedPeer.isNotBlank() || settings.protocol == Protocol.Gool) return
        cache.remember(cacheKey(settings), endpoint)
        if (viaAuto) {
            cache.rememberAuto(network, settings.protocol, endpoint)
            cache.rememberAutoFallback(network, null)
        }
    }

    private fun forget(settings: WarpSettings, viaAuto: Boolean) {
        cache.forget(cacheKey(settings))
        if (viaAuto) cache.forgetAuto(network)
    }

    /**
     * The other transports, in the order worth trying when one is blocked.
     *
     * Deliberately starts with the one that looks least like the chosen one:
     * if MASQUE over QUIC is being dropped, the next thing to try is not the
     * other MASQUE but a different protocol entirely.
     */
    private fun alternatives(chosen: Protocol): List<Protocol> = when (chosen) {
        // Every automatic attempt already tries them all.
        Protocol.Auto -> emptyList()
        Protocol.Gool -> listOf(Protocol.MasqueH3, Protocol.WireGuard, Protocol.MasqueH2, Protocol.Psiphon)
        Protocol.MasqueH3 -> listOf(Protocol.WireGuard, Protocol.MasqueH2, Protocol.Gool, Protocol.Psiphon)
        Protocol.MasqueH2 -> listOf(Protocol.WireGuard, Protocol.MasqueH3, Protocol.Gool, Protocol.Psiphon)
        Protocol.WireGuard -> listOf(Protocol.MasqueH3, Protocol.MasqueH2, Protocol.Gool, Protocol.Psiphon)
        // When the network outside Cloudflare will not answer, Cloudflare may.
        Protocol.Psiphon -> listOf(Protocol.MasqueH2, Protocol.MasqueH3, Protocol.WireGuard, Protocol.Tor)
        Protocol.Tor -> listOf(Protocol.Psiphon, Protocol.MasqueH2, Protocol.MasqueH3, Protocol.WireGuard)
        // The V2Ray tab keeps its own path: it never falls back to Home's protocols.
        Protocol.Configs -> emptyList()
        Protocol.Dns -> emptyList()
        Protocol.Mine -> listOf(Protocol.Configs)
    }

    /** Picks a local port nothing is sitting on, starting from the chosen one. */
    private fun withFreePort(settings: WarpSettings): WarpSettings {
        val loopback = InetAddress.getByName("127.0.0.1")
        for (port in settings.socksPort..(settings.socksPort + 40)) {
            val free = runCatching { ServerSocket(port, 1, loopback).close() }.isSuccess
            if (free) {
                if (port != settings.socksPort) {
                    log.warn("[-] 127.0.0.1:${settings.socksPort} is still busy, using $port instead")
                }
                return if (port == settings.socksPort) settings else settings.copy(socksPort = port)
            }
        }
        log.error("[!] no free local port near ${settings.socksPort}")
        return settings
    }

    /**
     * Deletes the core's own `*-lastconn.toml` before every attempt.
     *
     * Reusing the last working gateway made the first connection instant but
     * pinned the session to whatever edge happened to answer first, which on
     * warp-in-warp was regularly a slow one. Scanning every time costs a few
     * seconds and picks the route on merit instead.
     */
    private fun clearGatewayCache() {
        identityDir.listFiles()
            ?.filter { it.isFile && it.name.contains("lastconn") }
            ?.forEach { it.delete() }
    }

    /**
     * The phone's identity for [settings], or with [spare] a second one: two
     * tunnels on one identity push each other out at Cloudflare, so a tunnel
     * opened beside the session's runs on the other.
     */
    private suspend fun identityFor(settings: WarpSettings, spare: Boolean = false): CoreResult<Identity> = opening.withLock {
        val transport = settings.protocol.transport
        val key = if (spare) "$transport.spare" else transport
        identities[key]?.let {
            if (!spare) _identity.value = it
            return@withLock CoreResult.Ok(it)
        }
        log.info("[*] opening ${if (spare) "a second " else ""}$transport identity")
        val folder = if (spare) File(identityDir, "probe").apply { mkdirs() } else identityDir
        val opened = core.openIdentity(File(folder, "warp.toml").absolutePath, transport)
        if (opened is CoreResult.Ok) {
            val identity = opened.value
            identities[key] = identity
            if (!spare) _identity.value = identity
            log.good("[+] identity ready: device=${identity.deviceId} ipv4=${identity.ipv4}")
        }
        opened
    }

    private companion object {
        const val NETWORK_POLL_MS = 500L
        const val NETWORK_WAIT_MS = 30_000L
        const val BACKOFF_MS = 1_000L

        /** Long enough to stop draining the battery while out of coverage. */
        const val MAX_BACKOFF_MS = 60_000L

        /** Failures on one transport before the next one is worth a try. */
        const val ATTEMPTS_PER_TRANSPORT = 2

        /** Psiphon starts first, then one MASQUE handshake through it. */
        const val HANDOFF_LIMIT_MS = 200_000L

        /** The region-unlock exit listens this far above the tunnel's own port. */
        const val RELAY_PORT_OFFSET = 10

        /** Psiphon's first start downloads its server list; later ones take ~20s. */
        const val RELAY_STARTUP_MS = 75_000L

        /** Known edges tried per identity beside the scan. */
        const val MAX_KNOWN_TRIES = 2

        /**
         * The shared list is a head start, never worth waiting long for. Above
         * the board's own direct timeouts, so a blocked board still falls back
         * to the list kept from the last connection.
         */
        const val SHARED_FETCH_MS = 4_000L

        /** WARP is up within this on a line that lets it through; past it Psiphon starts beside it. */
        const val STANDBY_AFTER_MS = 6_000L

        /** WARP is faster, so it gets this long to overtake a Psiphon that came up first. */
        const val STANDBY_GRACE_MS = 3_000L

        /** The speed check: short, at most ~2 MB. */
        const val JUDGE_BYTES = 2_000_000
        const val JUDGE_WINDOW_MS = 2_500L

        /** The apps' first burst goes before the speed check. */
        const val SETTLE_MS = 4_000L

        /** The session edge's upload, measured once it is up. */
        const val UPLOAD_BYTES = 384 * 1024

        /** Below this (about 2.4 Mbit/s) Instagram video stalls; something better is looked for. */
        const val SLOW_KBPS = 300L

        /** The scout's find must carry at least this, and twice the session plus a margin, to move to it. */
        const val SWAP_MIN_KBPS = 1_000L
        const val SWAP_MARGIN_KBPS = 300L

        /** Looks for something faster in a session too slow for video, and what each may take. */
        const val IMPROVE_ROUNDS = 3
        const val IMPROVE_EVERY_MS = 60_000L
        const val IMPROVE_LIMIT_MS = 40_000L

        /** A move waits for a pause in the traffic, but not for ever. */
        const val PAUSE_WAIT_MS = 15_000L
        const val PAUSE_SAMPLE_MS = 1_000L
        const val PAUSE_BYTES = 24 * 1024L

        /** How long the old tunnel outlives the move to the new one. */
        const val OLD_ROUTE_LINGER_MS = 2_000L

        /** A shared edge's score is worth this much (percent) of one measured on this phone. */
        const val BOARD_HANDICAP = 130L

        /** The confirming download: small, and short even on a crawling line. */
        const val GUARD_BYTES = 1_000_000
        const val GUARD_WINDOW_MS = 2_000L

        /** Confirmed slowdowns acted on per [REFRESH_WINDOW_MS]; past that the line is just slow today. */
        const val MAX_REFRESHES = 4
        const val REFRESH_WINDOW_MS = 60 * 60_000L

        /** Tunnels replaced under the same capture per [SEAMLESS_WINDOW_MS]. */
        const val MAX_SEAMLESS = 5
        const val SEAMLESS_WINDOW_MS = 10 * 60_000L

        /** How long a ping waits for a protocol before showing it as not answering. */
        const val PROBE_SCAN_MS = 8_000L

        /** [reach] for a protocol that did not answer. */
        const val NO_ANSWER = -1L

        const val POLL_MS = 1_000L
        const val SPEED_LOG_POLLS = 60L
        const val STABLE_MS = 30_000L
        const val MANAGED_STARTUP_MS = 90_000L

        /** Warp in warp where it carried before, or beside a session. */
        const val GOOL_AGAIN_STARTUP_MS = 30_000L
        const val GOOL_PORT_OFFSET = 220
        const val PORT_RELEASE_MS = 1_500L

        /** What automatic tries, all at once. */
        val AUTO_CANDIDATES = listOf(Protocol.MasqueH2, Protocol.MasqueH3, Protocol.WireGuard)

        /** 100-byte pieces 20 ms apart carried 647 KB/s where 40/10 gave 160–419 (MCI, by day). */
        const val TUNED_FRAGMENT_SIZE = 100
        const val TUNED_FRAGMENT_DELAY_MS = 20

        /** How long a direct tunnel gets to show real data after it says it is up; Tor builds circuits slowly. */
        fun directReachMs(protocol: Protocol): Long = when (protocol) {
            Protocol.Tor, Protocol.Dns -> 60_000L
            else -> 25_000L
        }

        /** Psiphon usually connects in 10–30 s; Tor through Snowflake can take two minutes. */
        const val PSIPHON_STARTUP_MS = 60_000L
        const val TOR_STARTUP_MS = 150_000L

        /** With the way abroad cut, hundreds of resolvers may have to be tried before one carries. */
        const val DNS_STARTUP_MS = 180_000L

        /** The first connection on a network fetches and tests the public configs. */
        const val CONFIGS_STARTUP_MS = 150_000L

        /** A session settles before the config lists are fetched through it. */
        const val CONFIGS_WARM_DELAY_MS = 30_000L

        /** How often a long session looks again; the pool itself decides whether it is old. */
        const val CONFIGS_WARM_EVERY_MS = 30 * 60_000L
        const val DIRECT_PROBE_MS = 30_000L
        const val DIRECT_MISSES = 3

        /** On Psiphon or Tor through Automatic, when WARP is looked for beside it, and the most it backs off to. */
        const val FIRST_WARP_LOOK_MS = 45_000L
        const val WARP_RETURN_MS = 3 * 60_000L
        const val MAX_WARP_RETURN_MS = 30 * 60_000L
    }
}

/**
 * Whether a tunnel that carries [found] KB/s is worth leaving one that
 * carries [current]: every move ends the open connections, so it has to be
 * plain. From a tunnel [outside] Cloudflare, WARP only has to match it.
 */
internal fun worthMoving(current: Long, found: Long, outside: Boolean): Boolean =
    found >= WORTH_MIN_KBPS && if (outside) found >= current else found >= maxOf(current * 2, current + WORTH_MARGIN_KBPS)

private const val WORTH_MIN_KBPS = 300L
private const val WORTH_MARGIN_KBPS = 150L
