package io.github.mhammaddawudi.freeport.core

import java.net.Inet6Address
import java.net.NetworkInterface

/** Whether the phone's own line, not a VPN over it, has a public IPv6 address. */
internal object NativeIpv6 {
    fun isAvailable(): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback && !it.isPointToPointVpn() }
            .flatMap { it.inetAddresses.asSequence() }
            .any { it is Inet6Address && isPublic(it.address) }
    }.getOrDefault(false)

    private fun NetworkInterface.isPointToPointVpn(): Boolean = name.startsWith("tun") || name.startsWith("ppp")

    /** 2000::/3, the block public addresses come from. */
    internal fun isPublic(address: ByteArray): Boolean = address.size == 16 && (address[0].toInt() and 0xE0) == 0x20
}
