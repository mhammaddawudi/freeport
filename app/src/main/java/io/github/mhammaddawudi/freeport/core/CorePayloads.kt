package io.github.mhammaddawudi.freeport.core

import org.json.JSONArray
import org.json.JSONObject
import io.github.mhammaddawudi.freeport.data.WarpSettings
import io.github.mhammaddawudi.freeport.data.Protocol
import io.github.mhammaddawudi.freeport.data.ScanMode

/**
 * Builds the JSON payloads `ffi.rs` deserialises.
 *
 * Field names here match the `#[derive(Deserialize)]` structs exactly:
 * `OpenPayload`, `ScanPayload` and `TunnelPayload`. Serde is strict about
 * types but tolerant about missing fields — every optional one is `#[serde
 * (default)]` — so anything the user left alone is simply left out and the
 * core's own default applies.
 *
 * These are shared by both core implementations so the mock exercises the
 * same payload construction the native path uses.
 */
internal object CorePayloads {

    fun open(path: String, transport: String): String = JSONObject()
        .put("path", path)
        .put("transport", transport)
        .toString()

    fun scan(settings: WarpSettings, excluded: Set<String> = emptySet()): String {
        val payload = JSONObject()
            .put("transport", settings.protocol.transport)
            .put("mode", scanWire(settings))
            .put("ip", settings.ipVersion.wire)
            .put("profile", settings.effectiveNoize.wire)
            .put("ech", settings.fetchEch && !settings.protocol.isTcp)

        carrier(settings)?.let { payload.put("http2", it) }

        // A pinned peer means the user does not want a scan at all; the core
        // takes the port list as the only candidate set, so narrow it to one.
        val pinned = parsePeer(settings.pinnedPeer)
        if (pinned != null) {
            payload.put("ports", JSONArray().put(pinned.second))
        }
        if (excluded.isNotEmpty()) payload.put("excluded", JSONArray(excluded.toList()))
        return payload.toString()
    }

    /** HTTP/2 or HTTP/3 for one MASQUE job, so both can run beside each other; null for the rest. */
    private fun carrier(settings: WarpSettings): Boolean? =
        settings.protocol.isTcp.takeIf { settings.protocol == Protocol.MasqueH2 || settings.protocol == Protocol.MasqueH3 }

    /**
     * Plain WireGuard without the region-unlock relay can take the device's
     * packets directly; everything else still needs tun2socks.
     */
    fun packetMode(settings: WarpSettings): Boolean =
        settings.protocol == Protocol.WireGuard && !settings.regionUnlock

    fun tunnel(endpoint: Endpoint, settings: WarpSettings): String {
        val payload = JSONObject()
            .put("peer", endpoint.socket)
            .put("transport", settings.protocol.transport)
            .put("socks", "127.0.0.1:${settings.socksPort}")
            .put("profile", settings.effectiveNoize.wire)
            .put("keepalive", settings.keepaliveSeconds)
            .put("ech", settings.fetchEch && !settings.protocol.isTcp)
            .put("packet", packetMode(settings))

        carrier(settings)?.let { payload.put("http2", it) }
        if (endpoint.name.isNotEmpty()) payload.put("name", endpoint.name)

        if (settings.httpProxyEnabled) {
            payload.put("http", "127.0.0.1:${settings.httpProxyPort}")
        }
        return payload.toString()
    }

    /**
     * The environment the core reads for the switches that have no payload
     * field — the HTTP/2 transport, ClientHello fragmenting and quick
     * reconnect all come from `WARP_*` variables rather than from JSON.
     *
     * Android gives no supported way to set environment variables for the
     * current process, so [NativeWarpCore] passes these through
     * `warp_core_start` as CLI arguments instead. The map is kept here
     * because it documents the correspondence, and because the mock prints it
     * into the log the way the real core would.
     */
    fun environment(settings: WarpSettings): Map<String, String> = buildMap {
        put("WARP_PROTOCOL", settings.protocol.transport)
        put("WARP_SOCKS", "127.0.0.1:${settings.socksPort}")
        put("WARP_SCAN", scanWire(settings))
        put("WARP_NOIZE", settings.effectiveNoize.wire)
        put("WARP_IP", settings.ipVersion.wire)
        // Always set: the variable outlives the session, and an empty one keeps the core's default.
        put("WARP_MASQUE_MTU", if (settings.masqueMtu > 0) settings.masqueMtu.toString() else "")
        // Always rescan: see WarpEngine.clearGatewayCache.
        put("WARP_QUICK_RECONNECT", "0")
        // QUIC stalls inside the tunnel and apps such as Instagram wait on it;
        // dropped, they use TCP at once.
        put("WARP_BLOCK_QUIC", "1")

        // Written both ways every time: a variable is only ever overwritten,
        // never removed, so an "on" left by an earlier MASQUE H2 session would
        // otherwise turn the next plain MASQUE one into H2 as well.
        val fragment = settings.protocol.isTcp && settings.fragmentEnabled
        put("WARP_MASQUE_HTTP2", if (settings.protocol.isTcp) "1" else "0")
        put("WARP_MASQUE_H2_FRAGMENT", if (fragment) "1" else "0")
        if (fragment) {
            put("WARP_MASQUE_H2_FRAGMENT_SIZE", settings.fragmentSize.toString())
            put("WARP_MASQUE_H2_FRAGMENT_DELAY", settings.fragmentDelayMs.toString())
        }
        if (!settings.protocol.isTcp) {
            put("WARP_WG_KEEPALIVE", settings.keepaliveSeconds.toString())
        }

        if (settings.pinnedPeer.isNotBlank()) {
            put("WARP_PEER", settings.pinnedPeer.trim())
        }

        // Always written, empty when off, for the same reason as above.
        put("WARP_HANDSHAKE_VIA", NativeExit.handoff(settings).orEmpty())
    }

    /**
     * The full argument list for `warp_core_start`, for the path where the
     * app hands the whole connection to the core rather than driving scan and
     * tunnel itself. Order follows `cli.rs`.
     */
    fun coreArguments(settings: WarpSettings, configDir: String): List<String> = buildList {
        val nat64 = NativeExit.nat64(settings)
        if (nat64 != null) {
            // Gool over MASQUE: the WireGuard hop goes out through a NAT64 in that country.
            add("--gool"); add("--nat64"); add(nat64)
        } else {
            addAll(settings.protocol.coreArguments)
        }
        add("--scan"); add(scanWire(settings))
        add("--noize"); add(settings.effectiveNoize.wire)
        add(
            when (settings.ipVersion) {
                io.github.mhammaddawudi.freeport.data.IpVersion.V4 -> "-4"
                io.github.mhammaddawudi.freeport.data.IpVersion.V6 -> "-6"
                io.github.mhammaddawudi.freeport.data.IpVersion.Dual -> "--dual"
            }
        )
        add("--bind"); add("127.0.0.1:${settings.socksPort}")
        if (!settings.protocol.transport.startsWith("masque")) {
            add("--keepalive"); add(settings.keepaliveSeconds.toString())
        }
        add("--config"); add("$configDir/warp.toml")

        add("--no-quick-reconnect")
        if (settings.pinnedPeer.isNotBlank()) {
            add("--peer"); add(settings.pinnedPeer.trim())
        }
        if (settings.protocol.isTcp && settings.fragmentEnabled) {
            add("--fragment")
            add("--fragment-size"); add(settings.fragmentSize.toString())
            add("--fragment-delay"); add(settings.fragmentDelayMs.toString())
        }
    }

    /**
     * The scan mode as the core should read it.
     *
     * Warp in warp keeps the balanced scan it has always had: its two hops
     * are chosen by the core in one go, and picking the first hop on a two
     * second window gave it noticeably slower routes.
     */
    fun scanWire(settings: WarpSettings): String =
        if (settings.protocol == Protocol.Gool && settings.scanMode == ScanMode.Swift) {
            ScanMode.Balanced.wire
        } else {
            settings.scanMode.wire
        }

    /** Splits `1.2.3.4:443` or `[2606:4700::1]:443` into host and port. */
    fun parsePeer(raw: String): Pair<String, Int>? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val separator = text.lastIndexOf(':')
        if (separator <= 0 || separator == text.length - 1) return null
        val host = text.substring(0, separator).removeSurrounding("[", "]")
        val port = text.substring(separator + 1).toIntOrNull() ?: return null
        if (port !in 1..65535 || host.isEmpty()) return null
        return host to port
    }
}
