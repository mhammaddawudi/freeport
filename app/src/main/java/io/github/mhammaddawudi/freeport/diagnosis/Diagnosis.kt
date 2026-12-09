package io.github.mhammaddawudi.freeport.diagnosis

import io.github.mhammaddawudi.freeport.core.CoreLog
import io.github.mhammaddawudi.freeport.core.ThroughputProbe
import io.github.mhammaddawudi.freeport.core.WarpCore
import io.github.mhammaddawudi.freeport.data.IpVersion
import io.github.mhammaddawudi.freeport.data.Protocol
import io.github.mhammaddawudi.freeport.data.WarpSettings
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A test build's look at how the line treats WARP at this hour.
 *
 * Round 2 found MASQUE H2 at 7 KB/s plain and ~300 KB/s with the
 * ClientHello fragmented, but one after the other, on a line whose state
 * changes by the minute. This round alternates the two three times on the
 * same edge, so drift cannot pass for a difference, tries other fragment
 * sizes, measures upload as well, and looks at WireGuard and warp-in-warp
 * once each to see whether they are open at this hour.
 *
 * Runs only while disconnected, on its own proxy ports. Everything goes to
 * the log, ending in one block of `[diag]` lines to copy.
 */
class Diagnosis(private val core: WarpCore, private val identityDir: File) {

    private val running = AtomicBoolean(false)
    private val results = mutableListOf<String>()
    private val tunnels = Tunnels(core, ::record)

    suspend fun run(base: WarpSettings) {
        if (!running.compareAndSet(false, true)) {
            CoreLog.warn("[diag] already running")
            return
        }
        results.clear()
        try {
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
            CoreLog.info("[diag] network test (round 3) started $stamp; about six minutes, keep the app open")
            record("round 3 · $stamp")
            record("bare · cloudflare", Download.sample(null, Download.CLOUDFLARE, BARE_MS))
            runCatching { masque(base) }.onFailure { record("MASQUE H2: stopped — ${it.message}") }
            runCatching { wireGuard(base) }.onFailure { record("WireGuard: stopped — ${it.message}") }
            runCatching { gool(base) }.onFailure { record("warp-in-warp: stopped — ${it.message}") }
            CoreLog.good("[diag] ===== results: copy from here =====")
            results.forEach { CoreLog.info("[diag] $it") }
            CoreLog.good("[diag] ===== end =====")
        } finally {
            running.set(false)
        }
    }

    /** Plain and fragmented in turn, three times each on one edge, then other fragment sizes. */
    private suspend fun masque(base: WarpSettings) {
        val plain = proxyOnly(base, Protocol.MasqueH2).copy(fragmentEnabled = false)
        tunnels.prepare(plain)
        val identity = tunnels.identity(File(identityDir, "warp.toml"), Protocol.MasqueH2) ?: return record("MASQUE H2: no identity")
        try {
            val (edge, _) = tunnels.scan(identity, plain) ?: return record("MASQUE H2: scan found no edge")
            tunnels.settle()
            val variants = List(ROUNDS) { listOf(plain, fragmented(plain, 40, 10)) }.flatten() +
                listOf(fragmented(plain, 20, 5), fragmented(plain, 100, 20), fragmented(plain, 10, 2))
            variants.forEachIndexed { index, settings ->
                tunnels.prepare(settings)
                tunnels.open(identity, edge, settings) { port ->
                    val sample = Download.sample(port, Download.CLOUDFLARE, SAMPLE_MS)
                    // Upload once per kind: posting reels and Telegram files is half of it.
                    val up = if (index < 2) ThroughputProbe.upload(port, UPLOAD_BYTES) else null
                    record("MASQUE H2 · ${name(settings)} · ${index + 1}${up?.let { " · up $it KB/s" } ?: ""}", sample)
                }
            }
        } finally {
            tunnels.prepare(plain)
            tunnels.close(listOf(identity))
        }
    }

    /** Whether WireGuard opens at all at this hour: one edge, fresh connections and a held download. */
    private suspend fun wireGuard(base: WarpSettings) {
        val settings = proxyOnly(base, Protocol.WireGuard)
        tunnels.prepare(settings)
        val identity = tunnels.identity(File(identityDir, "warp.toml"), Protocol.WireGuard) ?: return record("WireGuard: no identity")
        try {
            val (edge, _) = tunnels.scan(identity, settings) ?: return record("WireGuard: scan found no edge")
            tunnels.open(identity, edge, settings) { port ->
                val opens = opens(port)
                val up = ThroughputProbe.upload(port, UPLOAD_BYTES)
                record("WireGuard · ${edge.socket} · opens $opens/$OPENS · up ${up ?: 0} KB/s", Download.sample(port, Download.CLOUDFLARE, SAMPLE_MS))
            }
        } finally {
            tunnels.close(listOf(identity))
        }
    }

    /** Warp-in-warp, the way the app runs it: the core handles both hops itself. */
    private suspend fun gool(base: WarpSettings) {
        val settings = proxyOnly(base, Protocol.Gool)
        tunnels.prepare(settings)
        tunnels.managed(settings, identityDir.absolutePath) { port ->
            val opens = opens(port)
            val up = ThroughputProbe.upload(port, UPLOAD_BYTES)
            record("warp-in-warp · opens $opens/$OPENS · up ${up ?: 0} KB/s", Download.sample(port, Download.CLOUDFLARE, SAMPLE_MS))
        }
    }

    /** Fresh connections one after another: what each new reel or image does. */
    private suspend fun opens(port: Int): Int = (1..OPENS).count {
        Download.sample(port, Download.CLOUDFLARE, OPEN_WINDOW_MS, timeoutMs = OPEN_TIMEOUT_MS) != null
    }

    private fun fragmented(plain: WarpSettings, size: Int, delayMs: Int) =
        plain.copy(fragmentEnabled = true, fragmentSize = size, fragmentDelayMs = delayMs)

    private fun name(settings: WarpSettings) =
        if (settings.fragmentEnabled) "fragmented ${settings.fragmentSize}/${settings.fragmentDelayMs}ms" else "plain"

    // Proxy mode for every tunnel here: region unlock is what keeps WireGuard
    // off the packet path, and it changes nothing else in the payload.
    private fun proxyOnly(base: WarpSettings, protocol: Protocol) = base.copy(
        protocol = protocol, ipVersion = IpVersion.V4, regionUnlock = true, pinnedPeer = "",
        socksPort = Tunnels.PORT_BASE, httpProxyEnabled = false,
    )

    private fun record(line: String, sample: Sample?) = record("$line: ${describe(sample)}")

    private fun record(line: String) {
        results += line
        CoreLog.info("[diag] $line")
    }

    private companion object {
        const val BARE_MS = 5_000L
        const val SAMPLE_MS = 10_000L
        const val ROUNDS = 3
        const val OPENS = 6
        const val OPEN_WINDOW_MS = 1_500L
        const val OPEN_TIMEOUT_MS = 5_000
        const val UPLOAD_BYTES = 1_000_000
    }
}

/** A sample as one line: rate, the start against the end, and how much of it stood still. */
internal fun describe(sample: Sample?): String =
    if (sample == null) {
        "nothing came through (${Download.lastFailure})"
    } else {
        "${sample.kbps} KB/s (first 2s ${sample.earlyKbps}, last 3s ${sample.lateKbps}, " +
            "stalled ${sample.stalls * Sample.SLICE_MS / 1000.0}s, longest ${sample.longestStallMs / 1000.0}s, first byte ${sample.firstByteMs} ms)"
    }
