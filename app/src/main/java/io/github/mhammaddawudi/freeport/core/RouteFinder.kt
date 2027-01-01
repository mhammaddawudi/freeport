package io.github.mhammaddawudi.freeport.core

import io.github.mhammaddawudi.freeport.data.IpVersion
import io.github.mhammaddawudi.freeport.data.Protocol
import io.github.mhammaddawudi.freeport.data.ScanMode
import io.github.mhammaddawudi.freeport.data.WarpSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap

/** A tunnel that is open and has carried data from outside; the device may not be on it yet. */
internal class Route(
    /** What it was opened with; its `socksPort` is where its proxy listens. */
    val settings: WarpSettings,
    /** Null for a tunnel that picks its own servers. */
    val endpoint: Endpoint?,
    val viaAuto: Boolean,
    /** It runs on the second identity, so the next one beside it must use the first. */
    val spare: Boolean = false,
    val identity: Identity? = null,
    val job: JobHandle? = null,
    val tunnel: DirectTunnel? = null,
)

/** One search for a [Route]. */
internal class RouteSearch(
    /** The protocols to look on, each with its settings. */
    val wanted: List<WarpSettings>,
    /** Edges that carried before, tried at once, best first. */
    val known: List<Pair<WarpSettings, Endpoint>> = emptyList(),
    /** More of them, from a list that takes a moment to get. */
    val alsoKnown: suspend () -> List<Pair<WarpSettings, Endpoint>> = { emptyList() },
    val scan: Boolean = true,
    /** A tunnel outside Cloudflare, started when WARP is not up after [standbyAfterMs]. */
    val standby: WarpSettings? = null,
    val standbyAfterMs: Long = 0,
    /** How long WARP may still overtake the standby once that is up. */
    val standbyGraceMs: Long = 0,
    val viaAuto: Boolean = false,
    val spare: Boolean = false,
    val excluded: () -> Set<String> = { emptySet() },
    val limitMs: Long = LIMIT_MS,
) {
    companion object {
        const val LIMIT_MS = 60_000L

        /** One protocol picked by hand gets less: what follows it is another protocol. */
        const val PICKED_LIMIT_MS = 40_000L
    }
}

/**
 * Finds a way out: known edges and fresh scans of every wanted protocol at
 * once, the first tunnel that carries real data wins.
 */
internal class RouteFinder(
    private val core: WarpCore,
    private val scope: CoroutineScope,
    private val events: Events,
    private val direct: Map<Protocol, DirectTunnel> = emptyMap(),
    private val log: CoreLog = CoreLog,
    private val healthy: suspend (port: Int, opensNeeded: Int) -> Boolean = { port, opens -> SocksProbe.healthy(port, opens) },
    private val hasIpv6: () -> Boolean = NativeIpv6::isAvailable,
) {

    enum class Failure {
        /** The tunnel did not come up in time. */
        NotUp,

        /** The edge turned the tunnel down, and would again. */
        Refused,

        /** Up, but nothing from outside came through. */
        CarriesNothing,
    }

    /** What a search learns on the way, whoever wins. */
    interface Events {
        suspend fun identity(settings: WarpSettings, spare: Boolean): CoreResult<Identity>
        fun answered(settings: WarpSettings, endpoint: Endpoint)

        /** A scan ran to its end and found nothing. */
        fun silent(settings: WarpSettings, message: String)
        fun foundMore(settings: WarpSettings, endpoints: List<Endpoint>)
        fun failed(settings: WarpSettings, endpoint: Endpoint, failure: Failure, reason: String)
    }

    private data class Candidate(val settings: WarpSettings, val endpoint: Endpoint?, val known: Boolean = false) {
        val key get() = "${settings.protocol.id}/${endpoint?.socket}"
    }

    @Volatile private var lastRace: ConnectRace<Candidate, Route>? = null

    /** Null when nothing carried within the search's limit. */
    suspend fun find(search: RouteSearch): Route? {
        // The clients of the race before must be gone before new ones start.
        lastRace?.running?.join()
        val won = java.util.concurrent.atomic.AtomicReference<Route?>()
        try {
            return race(search, won::set)
        } catch (e: Throwable) {
            withContext(NonCancellable) { won.get()?.let { close(it) } }
            throw e
        }
    }

    private suspend fun race(search: RouteSearch, onWon: (Route) -> Unit): Route? = coroutineScope {
        val together = runTogether(search)
        if (together) core.applyEnvironment(search.wanted.firstOrNull { it.protocol.isTcp } ?: search.wanted.first())
        val candidates = Channel<Candidate>(Channel.UNLIMITED)
        val failed = ConcurrentHashMap.newKeySet<String>()
        val offered = ConcurrentHashMap.newKeySet<String>()
        fun offer(candidate: Candidate) {
            if (offered.add(candidate.key)) candidates.trySend(candidate)
        }
        search.known.forEach { (settings, endpoint) -> offer(Candidate(settings, endpoint, known = true)) }
        val looking = launch {
            coroutineScope {
                launch { search.alsoKnown().forEach { (settings, endpoint) -> offer(Candidate(settings, endpoint, known = true)) } }
                if (search.scan) {
                    // A known edge that still works is up within this, and spares the line a scan.
                    if (search.known.isNotEmpty()) delay(SCAN_HEAD_START_MS)
                    search.wanted.forEach { settings -> launch { scan(settings, search, failed, ::offer) } }
                }
                search.standby?.let { settings ->
                    launch {
                        delay(search.standbyAfterMs)
                        offer(Candidate(settings, null))
                    }
                }
            }
            candidates.close()
        }
        val race = ConnectRace<Candidate, Route>(
            scope = scope,
            lane = { if (together) laneOf(it.settings.protocol) else "one" },
            patience = {
                when {
                    it.endpoint == null -> STANDBY_PATIENCE_MS
                    NativeExit.handoff(it.settings) != null -> HANDOFF_STARTUP_MS
                    it.known -> KNOWN_PATIENCE_MS
                    else -> FOUND_PATIENCE_MS
                }
            },
            open = { open(it, search, together) },
            discard = { close(it) },
            onWon = onWon,
            onFailed = { failed += it.key },
        )
        lastRace = race
        try {
            race.run(candidates, search.limitMs)
        } finally {
            looking.cancel()
        }
    }

    /** Tunnels beside each other each need a port of their own, which a fixed one rules out. */
    private fun runTogether(search: RouteSearch): Boolean =
        search.wanted.none { it.proxyOnly || it.httpProxyEnabled || NativeExit.handoff(it) != null }

    private suspend fun scan(
        settings: WarpSettings,
        search: RouteSearch,
        failed: Set<String>,
        offer: (Candidate) -> Unit,
    ) {
        val identity = when (val opened = events.identity(settings, search.spare)) {
            is CoreResult.Ok -> opened.value
            is CoreResult.Err -> return log.warn("[-] ${settings.protocol.displayName} identity: ${opened.message}")
        }
        repeat(SCANS) { turn ->
            val skip = search.excluded() + failed.map { it.substringAfter('/') }
            val scanned = withTimeoutOrNull(SCAN_MS) {
                core.scan(identity, scanSettings(settings, turn), skip, onRunnersUp = { events.foundMore(settings, it) }) {}
            }
            when (scanned) {
                is CoreResult.Ok -> {
                    val candidate = Candidate(settings, scanned.value)
                    log.info("[+] ${settings.protocol.displayName} ${scanned.value.socket} answered in ${scanned.value.rttMs}ms")
                    events.answered(settings, scanned.value)
                    offer(candidate)
                    // It is being opened; look again only once it has failed.
                    while (candidate.key !in failed) delay(FAILED_POLL_MS)
                }
                is CoreResult.Err -> {
                    log.warn("[-] ${settings.protocol.displayName}: ${scanned.message}")
                    events.silent(settings, scanned.message)
                    delay(RESCAN_DELAY_MS)
                }
                null -> log.info("[-] ${settings.protocol.displayName}: no answer yet, looking again")
            }
        }
    }

    /**
     * The first look takes the first edge that answers: what it is worth
     * shows when its tunnel is opened, and a few seconds spent comparing
     * handshakes are seconds the person waits.
     */
    private fun scanSettings(settings: WarpSettings, turn: Int): WarpSettings {
        val quick = if (turn == 0 && settings.scanMode == ScanMode.Smart) settings.copy(scanMode = ScanMode.Turbo) else settings
        // Some operators filter Cloudflare's IPv4 edges and leave IPv6 alone.
        val dual = settings.protocol.transport == "masque" && settings.ipVersion == IpVersion.V4 && hasIpv6()
        return if (dual) quick.copy(ipVersion = IpVersion.Dual) else quick
    }

    private suspend fun open(candidate: Candidate, search: RouteSearch, together: Boolean): Route? {
        val protocol = candidate.settings.protocol
        val settings = if (together) {
            candidate.settings.copy(socksPort = freePort(candidate.settings.socksPort + laneOffset(protocol)))
        } else {
            candidate.settings
        }
        val endpoint = candidate.endpoint
            ?: return openDirect(settings, STANDBY_STARTUP_MS, STANDBY_REACH_MS, search.viaAuto).fold(
                { route ->
                    if (!keepUnlessCancelled(route, search.standbyGraceMs)) null else route
                },
                { reason ->
                    log.warn("[-] $reason")
                    null
                },
            )
        val identity = events.identity(settings, search.spare).valueOrNull() ?: return null
        if (together) {
            // The one switch the two MASQUE carriers may want different; the rest is in the payload.
            if (protocol.transport == "masque") core.setFixed("WARP_MASQUE_MTU", settings.masqueMtu.takeIf { it > 0 }?.toString().orEmpty())
        } else {
            core.applyEnvironment(settings)
        }
        log.info("[*] opening ${protocol.displayName} tunnel to ${endpoint.socket}${if (candidate.known) ", known from before" else ""}")
        // Not cancellable: a job started for a caller that is gone would run on unowned.
        val job = when (val started = withContext(NonCancellable) { core.startTunnel(identity, endpoint, settings) }) {
            is CoreResult.Ok -> started.value
            is CoreResult.Err -> {
                events.failed(settings, endpoint, Failure.NotUp, started.message)
                return null
            }
        }
        val route = Route(settings, endpoint, search.viaAuto, search.spare, identity, job)
        var kept = false
        try {
            val limit = if (NativeExit.handoff(settings) != null) HANDOFF_STARTUP_MS else STARTUP_MS
            core.awaitProxyReady(job, settings, limit)?.let { reason ->
                val failure = if (REFUSED.containsMatchIn(reason)) Failure.Refused else Failure.NotUp
                log.warn("[-] ${protocol.displayName} ${endpoint.socket}: $reason")
                events.failed(settings, endpoint, failure, reason)
                return null
            }
            if (settings.pinnedPeer.isBlank() && !healthy(settings.socksPort, if (search.viaAuto) SocksProbe.OPENS_NEEDED else 1)) {
                log.warn("[-] ${protocol.displayName} ${endpoint.socket} opened but nothing outside answered through it")
                events.failed(settings, endpoint, Failure.CarriesNothing, "opened but carried nothing")
                return null
            }
            kept = true
            return route
        } finally {
            if (!kept) withContext(NonCancellable) { close(route) }
        }
    }

    /** Leaves WARP [graceMs] to come up first; closes [route] when it did. */
    private suspend fun keepUnlessCancelled(route: Route, graceMs: Long): Boolean {
        var kept = false
        try {
            delay(graceMs)
            kept = true
        } finally {
            if (!kept) withContext(NonCancellable) { close(route) }
        }
        return kept
    }

    /** Either the route or why there is none. */
    class Opened(val route: Route?, val reason: String) {
        suspend fun <R> fold(up: suspend (Route) -> R, failed: suspend (String) -> R): R = route?.let { up(it) } ?: failed(reason)
    }

    /** Opens Psiphon, Tor or a V2Ray config on the port in [settings]. */
    suspend fun openDirect(settings: WarpSettings, startupMs: Long, reachMs: Long, viaAuto: Boolean): Opened {
        val tunnel = direct[settings.protocol]?.takeIf { it.isAvailable }
            ?: return Opened(null, "${settings.protocol.displayName} is not in this build")
        val route = Route(settings, null, viaAuto, spare = true, tunnel = tunnel)
        // Closed however this ends, a disconnect while it is still starting
        // included: a client left running would hold the port and the line.
        var kept = false
        try {
            tunnel.open(settings.socksPort, startupMs)?.let { return Opened(null, "${tunnel.name}: $it") }
            // Up is not the same as carrying: Psiphon reports a tunnel the
            // moment it has one, even to a server that then passes nothing.
            if (!reachesWithin(settings.socksPort, reachMs)) {
                return Opened(null, "${tunnel.name} came up but nothing outside answered through it")
            }
            kept = true
            return Opened(route, "")
        } finally {
            if (!kept) withContext(NonCancellable) { close(route) }
        }
    }

    /** Opens warp in warp, which the core runs on its own. */
    suspend fun openManaged(settings: WarpSettings, configDir: String, startupMs: Long, viaAuto: Boolean): Opened {
        val job = when (val started = withContext(NonCancellable) { core.startManaged(settings, configDir) }) {
            is CoreResult.Ok -> started.value
            is CoreResult.Err -> return Opened(null, "core: ${started.message}")
        }
        val route = Route(settings, null, viaAuto, job = job)
        var kept = false
        try {
            core.awaitProxyReady(job, settings, startupMs)?.let { return Opened(null, "core: $it") }
            if (viaAuto && !healthy(settings.socksPort, SocksProbe.OPENS_NEEDED)) {
                return Opened(null, "${settings.protocol.displayName} opened but nothing outside answered through it")
            }
            kept = true
            return Opened(route, "")
        } finally {
            if (!kept) withContext(NonCancellable) { close(route) }
        }
    }

    suspend fun close(route: Route) {
        route.tunnel?.let { withContext(Dispatchers.IO) { it.close() } }
        val job = route.job ?: return
        core.stopTunnel(job)
        // The next session moves to another port unless the person fixed it.
        if (route.settings.proxyOnly || route.settings.httpProxyEnabled) core.awaitProxyClosed(route.settings, PORT_RELEASE_MS)
    }

    /** Whether real data comes back through [port] before [withinMs] runs out. */
    private suspend fun reachesWithin(port: Int, withinMs: Long): Boolean = withTimeoutOrNull(withinMs) {
        while (!healthy(port, 1)) delay(REACH_RETRY_MS)
        true
    } ?: false

    companion object {
        /** How the core says an edge refused the tunnel itself, as opposed to not answering. */
        private val REFUSED = Regex("connect-ip status:? [45]\\d\\d")

        /** A tunnel to one edge gets this long when nothing else waits in its lane. */
        const val STARTUP_MS = 20_000L

        /** A MASQUE handshake made through Psiphon abroad: Psiphon starts first. */
        const val HANDOFF_STARTUP_MS = 150_000L

        /** An edge that worked before is up within this or has gone stale. */
        const val KNOWN_PATIENCE_MS = 4_000L
        const val FOUND_PATIENCE_MS = 8_000L

        const val SCAN_HEAD_START_MS = 1_500L
        const val SCAN_MS = 20_000L
        const val SCANS = 3
        const val RESCAN_DELAY_MS = 1_000L
        const val FAILED_POLL_MS = 200L

        const val STANDBY_STARTUP_MS = 60_000L
        const val STANDBY_REACH_MS = 25_000L
        const val STANDBY_PATIENCE_MS = 30_000L
        const val REACH_RETRY_MS = 500L

        /**
         * A brief grace period for a finished session to release its port.
         */
        const val PORT_RELEASE_MS = 1_500L

        /** MASQUE's two carriers share an identity, so they share a lane. */
        internal fun laneOf(protocol: Protocol): String = protocol.transport.takeUnless { protocol.isDirect } ?: "outside"

        /** Clear of the region-unlock exit (+10) and the scout (+20). */
        internal fun laneOffset(protocol: Protocol): Int = when {
            protocol.isDirect -> 150
            protocol.transport == "masque" -> 0
            else -> 80
        }

        /** The first free local port from [start] on. */
        internal fun freePort(start: Int): Int {
            val loopback = InetAddress.getByName("127.0.0.1")
            val from = if (start + PORTS_TRIED > MAX_PORT) start - 1_000 else start
            return (from..from + PORTS_TRIED).firstOrNull { port ->
                runCatching { ServerSocket(port, 1, loopback).close() }.isSuccess
            } ?: from
        }
        private const val PORTS_TRIED = 40
        private const val MAX_PORT = 65_535
    }
}
