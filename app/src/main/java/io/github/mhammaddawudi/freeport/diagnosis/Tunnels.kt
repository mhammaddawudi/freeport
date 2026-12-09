package io.github.mhammaddawudi.freeport.diagnosis

import io.github.mhammaddawudi.freeport.core.CoreLog
import io.github.mhammaddawudi.freeport.core.CoreResult
import io.github.mhammaddawudi.freeport.core.Endpoint
import io.github.mhammaddawudi.freeport.core.Identity
import io.github.mhammaddawudi.freeport.core.JobHandle
import io.github.mhammaddawudi.freeport.core.WarpCore
import io.github.mhammaddawudi.freeport.data.Protocol
import io.github.mhammaddawudi.freeport.data.WarpSettings
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** Opening and closing the diagnosis's own tunnels, on ports of their own. */
internal class Tunnels(private val core: WarpCore, private val record: (String) -> Unit) {

    /** The `WARP_*` switches a tunnel reads when it starts (H2, fragmenting). */
    suspend fun prepare(settings: WarpSettings) = core.applyEnvironment(settings)

    suspend fun identity(file: File, protocol: Protocol): Identity? {
        file.parentFile?.mkdirs()
        val opened = withTimeoutOrNull(IDENTITY_MS) { core.openIdentity(file.absolutePath, protocol.transport) }
        if (opened is CoreResult.Err) CoreLog.warn("[diag] identity ${file.parentFile?.name}: ${opened.message}")
        return opened?.valueOrNull()
    }

    suspend fun scan(identity: Identity, settings: WarpSettings): Pair<Endpoint, List<Endpoint>>? {
        var others = emptyList<Endpoint>()
        val found = withTimeoutOrNull(SCAN_MS) {
            core.scan(identity, settings, onRunnersUp = { others = it }, onProgress = {})
        }?.valueOrNull() ?: return null
        CoreLog.info("[diag] ${settings.protocol.displayName}: best edge ${found.socket} (${found.rttMs} ms)")
        return found to others
    }

    /** The scan's own check holds a session open; Cloudflare refuses the identity until it clears. */
    suspend fun settle() = delay(SESSION_CLEARS_MS)

    /** Opens one tunnel on the base port, runs [block] through it, and closes it. */
    suspend fun open(identity: Identity, edge: Endpoint, settings: WarpSettings, block: suspend (Int) -> Unit) {
        val name = "${settings.protocol.displayName} · ${edge.socket}"
        val job = start(identity, edge, settings) ?: return record("$name: no tunnel — ${lastError}")
        try {
            block(settings.socksPort)
        } finally {
            stop(job, settings)
        }
    }

    /** Warp-in-warp: the core opens its identity, scans and builds both hops itself. */
    suspend fun managed(settings: WarpSettings, configDir: String, block: suspend (Int) -> Unit) {
        val job = when (val started = core.startManaged(settings, configDir)) {
            is CoreResult.Ok -> started.value
            is CoreResult.Err -> return record("${settings.protocol.displayName}: did not start — ${started.message}")
        }
        try {
            core.awaitProxyReady(job, settings, MANAGED_READY_MS)?.let { return record("${settings.protocol.displayName}: no tunnel — $it") }
            block(settings.socksPort)
        } finally {
            stop(job, settings)
        }
    }

    /** One tunnel per identity on the same edge, all downloading at once. */
    suspend fun together(identities: List<Identity>, edge: Endpoint, settings: WarpSettings, label: String, windowMs: Long) {
        val jobs = identities.mapIndexedNotNull { index, identity ->
            val own = settings.copy(socksPort = PORT_BASE + 1 + index)
            start(identity, edge, own)?.let { own to it }
        }
        try {
            if (jobs.isEmpty()) return record("$label · ${identities.size} tunnels: none came up ($lastError)")
            val samples = Download.together(jobs.map { it.first.socksPort }, Download.CLOUDFLARE, windowMs)
            val sum = samples.sumOf { it?.kbps ?: 0 }
            val each = samples.joinToString(" + ") { sample ->
                sample?.let { "${it.kbps} (stalled ${it.stalls * Sample.SLICE_MS / 1000.0}s)" } ?: "0"
            }
            record("$label · ${jobs.size} of ${identities.size} tunnels side by side · ${edge.socket}: $sum KB/s together = $each")
        } finally {
            jobs.forEach { (own, job) -> stop(job, own) }
        }
    }

    suspend fun close(identities: List<Identity>) = withContext(NonCancellable) {
        identities.forEach { core.closeIdentity(it) }
    }

    private var lastError = ""

    /**
     * Starts a tunnel and waits for its proxy; retried while Cloudflare still
     * holds the identity's last session (status 400), which clears in seconds.
     */
    private suspend fun start(identity: Identity, edge: Endpoint, settings: WarpSettings): JobHandle? {
        repeat(BUSY_TRIES) { attempt ->
            val job = when (val started = core.startTunnel(identity, edge, settings)) {
                is CoreResult.Ok -> started.value
                is CoreResult.Err -> {
                    lastError = started.message
                    return null
                }
            }
            val failed = core.awaitProxyReady(job, settings, READY_MS) ?: return job
            lastError = failed
            stop(job, settings)
            if (!failed.contains("status 400") || attempt == BUSY_TRIES - 1) return null
            CoreLog.info("[diag] ${edge.socket}: identity still busy, again in ${SESSION_CLEARS_MS / 1000}s")
        }
        return null
    }

    private suspend fun stop(job: JobHandle, settings: WarpSettings) = withContext(NonCancellable) {
        core.stopTunnel(job)
        core.awaitProxyClosed(settings, CLOSE_MS)
        delay(SESSION_CLEARS_MS)
    }

    companion object {
        const val PORT_BASE = 47_160
        private const val READY_MS = 25_000L
        private const val MANAGED_READY_MS = 90_000L
        private const val CLOSE_MS = 3_000L
        private const val SESSION_CLEARS_MS = 3_000L
        private const val SCAN_MS = 60_000L
        private const val IDENTITY_MS = 40_000L
        private const val BUSY_TRIES = 3
    }
}
