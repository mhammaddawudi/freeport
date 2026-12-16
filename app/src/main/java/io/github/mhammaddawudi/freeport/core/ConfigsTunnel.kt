package io.github.mhammaddawudi.freeport.core

import android.content.Context
import io.github.mhammaddawudi.freeport.core.configs.ConfigFeed
import io.github.mhammaddawudi.freeport.core.configs.ConfigPool
import io.github.mhammaddawudi.freeport.core.configs.ConfigTester
import io.github.mhammaddawudi.freeport.core.configs.ShareLink
import io.github.mhammaddawudi.freeport.core.configs.Xray
import io.github.mhammaddawudi.freeport.core.configs.label
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The public V2Ray configs shared on GitHub, as one protocol: the pool of
 * those that work on this network ([ConfigPool]), and the fastest of them
 * carried by Xray on the session's SOCKS port. A config that stops working
 * is set aside and the next one takes over on the reconnect.
 *
 * These servers belong to strangers: what crosses them unencrypted can be
 * read there. HTTPS, which is nearly everything, stays private.
 */
class ConfigsTunnel(
    private val context: Context,
    /** The edge board, where every phone's tests meet; empty for none. */
    board: String = "",
    private val log: CoreLog = CoreLog,
) : DirectTunnel {

    private val folder = File(context.filesDir, "configs")
    private val xray = Xray(File(context.applicationInfo.nativeLibraryDir, "libxray.so"), folder)
    private val tester = ConfigTester(xray, log, lowEnd = CrashGuard.isLowEnd(context))
    private val feed = ConfigFeed(folder, log, board = board)
    private val pool = ConfigPool(folder, feed, tester, log)

    /** Fetches the lists when GitHub is filtered and nothing else is up: Psiphon, briefly. */
    private val bootstrap = PsiphonDirect(context, log)

    @Volatile private var running: Xray.Running? = null
    @Volatile private var current: ShareLink? = null
    @Volatile private var openedAt = 0L
    @Volatile private var deepAt = 0L

    private val pinFile = File(folder, "pinned.txt")

    /** The config the user picked from the list, by [PublicNames.idOf]; null for automatic. */
    var pinned: String?
        get() = runCatching { pinFile.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
        set(value) {
            runCatching {
                folder.mkdirs()
                if (value.isNullOrEmpty()) pinFile.delete() else pinFile.writeText(value)
            }
            // Leaving a config by choice is not its failure.
            current = null
        }

    /** One pool build at a time: the first one in the background, or the one a connection needs. */
    private val building = kotlinx.coroutines.sync.Mutex()

    override val name = "V2Ray configs"
    override val isAvailable: Boolean get() = xray.isAvailable

    override val health: PsiphonRelay.Health
        get() = when {
            running?.isAlive == true -> PsiphonRelay.Health.Up
            else -> PsiphonRelay.Health.Stopped
        }

    override suspend fun open(socksPort: Int, timeoutMs: Long): String? = withContext(Dispatchers.IO) {
        close()
        if (!isAvailable) return@withContext "xray is not in this build"
        val network = NetworkKey.current(context)
        val started = System.currentTimeMillis()
        // A config that dropped soon after it was chosen is not tried first again.
        current?.takeIf { started - openedAt < QUICK_DROP_MS }?.let { pool.markFailed(network, it) }

        // An old pool still mostly works and answers in seconds: it is tried
        // first, and rebuilt only when it is too thin or nothing in it carried.
        // A first build already under way (see prepare) is waited for, not run twice.
        building.withLock {
            if (pool.candidates(network).size < ConfigPool.MIN_HEALTHY) rebuild(network, timeoutMs)
        }
        if (tryPool(network, socksPort, started, timeoutMs)) return@withContext null
        if (pool.isStale(network) && System.currentTimeMillis() - started < timeoutMs / 2) {
            rebuild(network, timeoutMs - (System.currentTimeMillis() - started))
            if (tryPool(network, socksPort, started, timeoutMs)) return@withContext null
        }
        "no working config on this network"
    }

    private suspend fun rebuild(network: String, budgetMs: Long) {
        log.info("[*] configs: building the pool for this network")
        val helpers = mutableListOf<AutoCloseable>()
        try {
            pool.refresh(network, budgetMs - TRY_RESERVE_MS, via = { routesToGitHub(network, helpers) })
        } finally {
            helpers.forEach { runCatching { it.close() } }
        }
    }

    /** True once a pooled config carries; the quickest that carries video wins. */
    private suspend fun tryPool(network: String, socksPort: Int, started: Long, timeoutMs: Long): Boolean {
        // A picked config goes first; when it does not carry, the pool takes over.
        pinned?.let(pool::find)?.let { link ->
            if (tryLink(link, socksPort) != null) return chose(network, link)
            log.warn("[-] configs: the chosen config did not carry; picking automatically")
            pool.markFailed(network, link)
        }
        // A slower one that works is kept in hand in case nothing better turns up.
        var fallback: Pair<ShareLink, Long>? = null
        for (link in pool.candidates(network).take(MAX_TRIES)) {
            if (System.currentTimeMillis() - started > timeoutMs - TRY_RESERVE_MS / 2) break
            val kbps = tryLink(link, socksPort)
            when {
                kbps == null -> pool.markFailed(network, link)
                kbps >= GOOD_KBPS -> return chose(network, link)
                else -> {
                    log.info("[*] configs: ${link.label} carries only $kbps KB/s, looking for a quicker one")
                    close()
                    if (fallback == null || kbps > fallback.second) fallback = link to kbps
                }
            }
        }
        val (link, _) = fallback ?: return false
        return tryLink(link, socksPort) != null && chose(network, link)
    }

    private fun chose(network: String, link: ShareLink): Boolean {
        current = link
        io.github.mhammaddawudi.freeport.core.subs.ActiveConfig.set(publicName(network, link))
        openedAt = System.currentTimeMillis()
        return true
    }

    /**
     * Local SOCKS ports that may reach GitHub when the bare line does not: a
     * config that worked here before, else Psiphon when no copy is kept.
     */
    private suspend fun routesToGitHub(network: String, helpers: MutableList<AutoCloseable>): List<Int> {
        val known = pool.candidates(network).firstOrNull()
        if (known != null) {
            val port = ConfigTester.freePorts(1).first()
            xray.start(listOf(Xray.Route(known, port)), "fetch").getOrNull()?.let {
                helpers += it
                log.info("[*] configs: fetching the lists through ${known.label}")
                return listOf(port)
            }
        }
        if (feed.hasCopy || !bootstrap.isAvailable) return emptyList()
        val port = ConfigTester.freePorts(1).first()
        log.info("[*] configs: fetching the lists through Psiphon")
        helpers += AutoCloseable { bootstrap.close() }
        return if (bootstrap.open(port, BOOTSTRAP_MS) == null) listOf(port) else emptyList()
    }

    /**
     * Builds a first, small pool on a network that has none, before anyone
     * presses connect: the V2Ray tab then lists configs, and the first
     * connection starts from tested ones instead of sieving the lists itself.
     */
    suspend fun prepare() = withContext(Dispatchers.IO) {
        if (!isAvailable || running != null || !building.tryLock()) return@withContext
        try {
            val network = NetworkKey.current(context)
            if (pool.candidates(network).size >= ConfigPool.MIN_HEALTHY) return@withContext
            log.info("[*] configs: building a first pool for this network")
            val helpers = mutableListOf<AutoCloseable>()
            try {
                pool.refresh(network, FIRST_BUDGET_MS, via = { routesToGitHub(network, helpers) }, first = true)
            } finally {
                helpers.forEach { runCatching { it.close() } }
            }
        } finally {
            building.unlock()
        }
    }

    /**
     * While another session is up: refreshes the lists through it and, when
     * this network's pool is old, rebuilds the pool in the background, so the
     * fastest configs are ready the moment V2Ray is chosen. The tests run
     * over the bare line, the way the configs will be used.
     */
    override suspend fun warm(socksPort: Int) {
        if (!isAvailable || running != null) return
        feed.refreshThrough(socksPort)
        pool.share(socksPort)
        val network = NetworkKey.current(context)
        // A deep sieve downloads a few megabytes per config: at most every few hours.
        val due = System.currentTimeMillis() - deepAt > DEEP_EVERY_MS
        if (pool.isStale(network) || (due && pool.isShallow())) {
            deepAt = System.currentTimeMillis()
            log.info("[*] configs: a deep sieve of the public configs in the background")
            pool.refresh(network, BACKGROUND_BUDGET_MS, deep = true)
        }
    }

    /** The pool as the V2Ray tab lists it: names, round trips and speeds, no links. */
    fun listing(): List<io.github.mhammaddawudi.freeport.core.configs.PublicNames.Listed> =
        pool.listing(NetworkKey.current(context))

    private fun publicName(network: String, link: ShareLink): String =
        io.github.mhammaddawudi.freeport.core.configs.PublicNames.of(
            pool.candidates(network).indexOfFirst { it.key == link.key }.coerceAtLeast(0),
            link,
        )

    /** Something pooled to try on this network, however old; [open] rebuilds what has gone stale. */
    override val isReady: Boolean get() = pool.candidates(NetworkKey.current(context)).isNotEmpty()

    override fun lastRttMs(): Long? = pool.bestDelay(NetworkKey.current(context))

    /** Serves [link] on [socksPort] and measures its download there; the speed, or null when it does not carry. */
    private suspend fun tryLink(link: ShareLink, socksPort: Int): Long? {
        val started = xray.start(listOf(Xray.Route(link, socksPort)), "session", udp = true).getOrElse {
            log.warn("[-] configs: xray refused ${link.label}: ${it.message?.take(120)}")
            return null
        }
        val delay = tester.answers(socksPort)
        if (delay == null) {
            log.warn("[-] configs: ${link.label} did not answer")
            started.close()
            return null
        }
        running = started
        val kbps = ThroughputProbe.measure(socksPort, CHECK_BYTES, CHECK_WINDOW_MS)?.kbps ?: 0L
        pool.noteSpeed(link, kbps)
        log.good("[+] configs: ${link.label} answers in ${delay}ms, $kbps KB/s")
        pool.markGood(link, delay, kbps)
        // The board is often filtered on the bare line; this session reaches it.
        Thread({ kotlinx.coroutines.runBlocking { pool.share(socksPort) } }, "configs-share").apply { isDaemon = true }.start()
        return kbps
    }

    override fun close() {
        io.github.mhammaddawudi.freeport.core.subs.ActiveConfig.set(null)
        running?.close()
        running = null
    }

    private companion object {
        const val MAX_TRIES = 8
        /** A config is checked for video speed before it carries the session. */
        const val CHECK_BYTES = 1_500_000
        const val CHECK_WINDOW_MS = 2_500L
        /** Fast enough for reels; a config below this is passed over while others remain. */
        const val GOOD_KBPS = 400L
        const val TRY_RESERVE_MS = 20_000L
        const val QUICK_DROP_MS = 5 * 60_000L
        const val BOOTSTRAP_MS = 60_000L
        const val BACKGROUND_BUDGET_MS = 300_000L
        const val FIRST_BUDGET_MS = 90_000L
        const val DEEP_EVERY_MS = 6 * 3_600_000L
    }
}
