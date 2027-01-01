package io.github.mhammaddawudi.freeport.core

import android.content.Context
import android.content.SharedPreferences
import io.github.mhammaddawudi.freeport.data.Protocol

/**
 * The last edge that carried a session well, per protocol.
 *
 * A fresh scan costs several seconds even when it goes well, and on most
 * days the edge that worked an hour ago still works. So the engine tries the
 * remembered one first with a short deadline, and only scans when it does
 * not come up. Only edges that held a session for a while are kept, and they
 * expire, so a route that has gone slow is not reused for long.
 */
interface EndpointCache {
    fun recall(key: String): Endpoint?
    fun remember(key: String, endpoint: Endpoint)
    fun forget(key: String)

    /** What Automatic last carried with on [network]: the protocol and its edge. */
    fun recallAuto(network: String): Pair<Protocol, Endpoint>?
    fun rememberAuto(network: String, protocol: Protocol, endpoint: Endpoint)
    fun forgetAuto(network: String)

    /**
     * The tunnel outside Cloudflare (V2Ray, Psiphon, Tor) that carried
     * Automatic on [network] while WARP did not, if that was recent; null
     * once WARP carries there again.
     */
    fun recallAutoFallback(network: String): Protocol? = null
    fun rememberAutoFallback(network: String, protocol: Protocol?) {}

    /** Every edge kept for [key], measured ones first and fastest first. See [EdgePool]. */
    fun pool(key: String): List<PooledEdge>
    fun addToPool(key: String, edges: List<SharedEdge>)
    fun dropFromPool(key: String, socket: String)

    /** When the protocol behind [key] last stalled mid-session; 0 when never. See [StallMemory]. */
    fun stalledAt(key: String): Long = 0L
    fun markStalled(key: String, at: Long) {}
}

class PrefsEndpointCache(
    context: Context,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = DEFAULT_TTL_MS,
) : EndpointCache {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override fun stalledAt(key: String): Long = prefs.getLong("$STALL_PREFIX$key", 0L)

    override fun markStalled(key: String, at: Long) {
        prefs.edit().putLong("$STALL_PREFIX$key", at).apply()
    }

    override fun recall(key: String): Endpoint? {
        val raw = prefs.getString(key, null) ?: return null
        val entry = decode(raw) ?: return null
        if (clock() - entry.savedAt > ttlMs) {
            forget(key)
            return null
        }
        return entry.endpoint
    }

    override fun remember(key: String, endpoint: Endpoint) {
        prefs.edit().putString(key, encode(endpoint, clock())).apply()
    }

    override fun forget(key: String) {
        prefs.edit().remove(key).apply()
    }

    override fun recallAuto(network: String): Pair<Protocol, Endpoint>? {
        val protocol = prefs.getString("$KEY_AUTO_PROTOCOL.$network", null)
            ?.let { id -> Protocol.entries.firstOrNull { it.id == id } }
            ?: return null
        val endpoint = recall("$KEY_AUTO_ENDPOINT.$network") ?: return null
        return protocol to endpoint
    }

    override fun rememberAuto(network: String, protocol: Protocol, endpoint: Endpoint) {
        prefs.edit()
            .putString("$KEY_AUTO_PROTOCOL.$network", protocol.id)
            .putString("$KEY_AUTO_ENDPOINT.$network", encode(endpoint, clock()))
            .apply()
    }

    override fun forgetAuto(network: String) {
        prefs.edit().remove("$KEY_AUTO_PROTOCOL.$network").remove("$KEY_AUTO_ENDPOINT.$network").apply()
    }

    override fun recallAutoFallback(network: String): Protocol? {
        val saved = prefs.getString("$KEY_AUTO_FALLBACK.$network", null) ?: return null
        val id = saved.substringBefore('|')
        val at = saved.substringAfter('|', "").toLongOrNull() ?: return null
        if (clock() - at > FALLBACK_TTL_MS) return null
        return Protocol.entries.firstOrNull { it.id == id }
    }

    override fun rememberAutoFallback(network: String, protocol: Protocol?) {
        val edit = prefs.edit()
        if (protocol == null) {
            edit.remove("$KEY_AUTO_FALLBACK.$network")
        } else {
            edit.putString("$KEY_AUTO_FALLBACK.$network", "${protocol.id}|${clock()}")
        }
        edit.apply()
    }

    @Synchronized
    override fun pool(key: String): List<PooledEdge> =
        EdgePool.tidy(EdgePool.decode(prefs.getString(POOL_PREFIX + key, null)), clock())

    @Synchronized
    override fun addToPool(key: String, edges: List<SharedEdge>) {
        if (edges.isEmpty()) return
        val now = clock()
        val merged = EdgePool.mergeAll(pool(key), edges.map { PooledEdge(it, now) }, now)
        prefs.edit().putString(POOL_PREFIX + key, EdgePool.encode(merged)).apply()
    }

    @Synchronized
    override fun dropFromPool(key: String, socket: String) {
        val kept = EdgePool.without(pool(key), socket)
        prefs.edit().putString(POOL_PREFIX + key, EdgePool.encode(kept)).apply()
    }

    private data class Entry(val endpoint: Endpoint, val savedAt: Long)

    companion object {
        private const val FILE = "warp.endpoints"
        private const val KEY_AUTO_PROTOCOL = "auto.protocol"
        private const val KEY_AUTO_ENDPOINT = "auto.endpoint"
        private const val KEY_AUTO_FALLBACK = "auto.fallback"

        /** A network where WARP did not carry is tried with WARP first again after this long. */
        private const val FALLBACK_TTL_MS = 12 * 60 * 60_000L
        private const val POOL_PREFIX = "pool."
        private const val STALL_PREFIX = "stall."

        /** Long enough to cover a day of reconnects, short enough to rescan daily. */
        const val DEFAULT_TTL_MS = 6 * 60 * 60 * 1000L

        /** `ip|port|rtt|savedAt`, then the server name if there is one. The ip may be IPv6, so no colons as separators. */
        internal fun encode(endpoint: Endpoint, savedAt: Long): String =
            (listOf(endpoint.ip, endpoint.port, endpoint.rttMs, savedAt) + listOf(endpoint.name).filter { it.isNotEmpty() })
                .joinToString("|")

        private fun decode(raw: String): Entry? {
            val parts = raw.split('|')
            if (parts.size !in 4..5) return null
            val port = parts[1].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            val rtt = parts[2].toLongOrNull() ?: return null
            val savedAt = parts[3].toLongOrNull() ?: return null
            if (parts[0].isBlank()) return null
            return Entry(Endpoint(parts[0], port, rtt, parts.getOrElse(4) { "" }), savedAt)
        }

        /** One slot per protocol and address family: a v4 edge is no use to a v6 scan. */
        fun keyOf(protocol: Protocol, ipFamily: String): String = "${protocol.id}.$ipFamily"
    }
}

/** Remembers nothing; for tests and for the simulated core. */
object NoEndpointCache : EndpointCache {
    override fun recall(key: String): Endpoint? = null
    override fun remember(key: String, endpoint: Endpoint) = Unit
    override fun forget(key: String) = Unit
    override fun recallAuto(network: String): Pair<Protocol, Endpoint>? = null
    override fun rememberAuto(network: String, protocol: Protocol, endpoint: Endpoint) = Unit
    override fun forgetAuto(network: String) = Unit
    override fun pool(key: String): List<PooledEdge> = emptyList()
    override fun addToPool(key: String, edges: List<SharedEdge>) = Unit
    override fun dropFromPool(key: String, socket: String) = Unit
}
