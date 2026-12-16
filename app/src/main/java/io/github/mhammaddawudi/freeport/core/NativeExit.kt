package io.github.mhammaddawudi.freeport.core

import io.github.mhammaddawudi.freeport.data.Protocol
import io.github.mhammaddawudi.freeport.data.WarpSettings

/**
 * Exit countries the core reaches by itself, without Psiphon carrying the
 * traffic behind the tunnel.
 *
 * - MASQUE over HTTP/3 makes its handshake through Psiphon in the chosen
 *   country, then moves the QUIC connection over to this line (QUIC
 *   connection migration): Cloudflare keeps the country it saw at the
 *   handshake and the traffic goes direct, at full speed. Only where the
 *   helper reaches the same Cloudflare node as this line: from Iran,
 *   Germany does.
 * - Warp in warp over MASQUE dials its WireGuard hop through a public NAT64,
 *   so the exit is the NAT64's country: the Netherlands, the UK, Finland or
 *   the US.
 *
 * Anything else, or once one of these fails on a network, keeps the Psiphon
 * relay behind the tunnel.
 */
object NativeExit {

    val HANDOFF_COUNTRIES = setOf("DE")
    val NAT64_COUNTRIES = setOf("NL", "GB", "FI", "US")

    /** The country the MASQUE handshake is made from, or null. */
    fun handoff(settings: WarpSettings): String? =
        settings.exitCountry.takeIf {
            settings.regionUnlock && settings.nativeExit &&
                settings.protocol == Protocol.MasqueH3 && it in HANDOFF_COUNTRIES
        }

    /** The NAT64 country warp in warp exits from, or null for the classic double hop. */
    fun nat64(settings: WarpSettings): String? =
        settings.exitCountry.takeIf {
            settings.regionUnlock && settings.nativeExit &&
                settings.protocol == Protocol.Gool && it in NAT64_COUNTRIES
        }

    /** The core exits in the chosen country itself, so no relay goes behind it. */
    fun covers(settings: WarpSettings): Boolean = handoff(settings) != null || nat64(settings) != null
}
