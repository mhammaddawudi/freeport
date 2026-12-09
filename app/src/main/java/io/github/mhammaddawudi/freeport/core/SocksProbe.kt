package io.github.mhammaddawudi.freeport.core

import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Asks a local SOCKS5 proxy to open a connection, and reports whether it did.
 *
 * Since 2.3.4 the core binds its port before the tunnel is up and holds it for
 * the whole run, so a port that accepts says nothing about the tunnel. A
 * granted CONNECT does: the proxy only grants one once it has reached the
 * host through the tunnel. Only the CONNECT is made; nothing is sent to the
 * host.
 */
object SocksProbe {
    const val HOST = "www.cloudflare.com"
    const val TIMEOUT_MS = 8_000

    /** Blocking; call it off the main thread. */
    fun carries(port: Int, host: String = HOST, timeoutMs: Int = TIMEOUT_MS): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
            socket.soTimeout = timeoutMs
            val output = socket.getOutputStream()
            val input = DataInputStream(socket.getInputStream())

            output.write(byteArrayOf(0x05, 0x01, 0x00))
            val greeting = ByteArray(2).also { input.readFully(it) }
            if (greeting[0] != 0x05.toByte() || greeting[1] != 0x00.toByte()) return@use false

            // An address goes as one, a name as a name for the proxy to resolve.
            val octets = host.split('.').mapNotNull { it.toIntOrNull()?.takeIf { n -> n in 0..255 } }
            val target = if (octets.size == 4) {
                byteArrayOf(0x01) + octets.map { it.toByte() }.toByteArray()
            } else {
                val name = host.toByteArray(Charsets.US_ASCII)
                byteArrayOf(0x03, name.size.toByte()) + name
            }
            output.write(byteArrayOf(0x05, 0x01, 0x00) + target + byteArrayOf(0x01, 0xBB.toByte()))
            val reply = ByteArray(4).also { input.readFully(it) }
            reply[1] == 0x00.toByte()
        }
    }.getOrDefault(false)

    /**
     * Sites outside Cloudflare, each answering plain HTTP on port 80. A tunnel
     * can carry Cloudflare's own hosts (the CONNECT above, the speed test)
     * while the rest of the internet stalls behind it; then Telegram and
     * Instagram never load although the session looks healthy.
     */
    private val OUTSIDE = listOf(
        "www.gstatic.com" to "/generate_204",
        "telegram.org" to "/",
        "www.instagram.com" to "/",
    )
    const val REACH_TIMEOUT_MS = 6_000

    /**
     * Whether real data comes back from outside Cloudflare: true as soon as
     * any of [OUTSIDE] answers with an HTTP status line. Blocking.
     */
    fun reaches(port: Int, timeoutMs: Int = REACH_TIMEOUT_MS): Boolean =
        OUTSIDE.any { (host, path) -> answers(port, host, path, timeoutMs) } &&
            TELEGRAM_DCS.any { dc -> carries(port, dc, timeoutMs) }

    /**
     * Of [tries] fresh connections one after another, how many answered.
     * A tunnel filtered in bursts lets one download through and drops most
     * new connections, so every new reel waits; one download cannot tell.
     * Stops as soon as too many have failed to reach [OPENS_NEEDED]. Blocking.
     */
    fun opens(port: Int, tries: Int = OPENS_TRIED, timeoutMs: Int = OPEN_TIMEOUT_MS): Int {
        var opened = 0
        for (index in 0 until tries) {
            val (host, path) = OUTSIDE[index % OUTSIDE.size]
            if (answers(port, host, path, timeoutMs)) opened++
            if (opened + (tries - index - 1) < OPENS_NEEDED) break
        }
        return opened
    }
    const val OPENS_TRIED = 4
    const val OPENS_NEEDED = 3
    private const val OPEN_TIMEOUT_MS = 4_000

    /**
     * Telegram's own data centres, by address: the app talks to these, not to
     * telegram.org, and a filter can stall them while web pages still load.
     * The proxy grants a CONNECT only once the TCP handshake with one is done.
     */
    private val TELEGRAM_DCS = listOf("149.154.167.51", "149.154.175.53", "91.108.56.130")

    private fun answers(port: Int, host: String, path: String, timeoutMs: Int): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
            socket.soTimeout = timeoutMs
            val output = socket.getOutputStream()
            val input = DataInputStream(socket.getInputStream())

            output.write(byteArrayOf(0x05, 0x01, 0x00))
            val greeting = ByteArray(2).also { input.readFully(it) }
            if (greeting[0] != 0x05.toByte() || greeting[1] != 0x00.toByte()) return@use false

            val name = host.toByteArray(Charsets.US_ASCII)
            output.write(byteArrayOf(0x05, 0x01, 0x00, 0x03, name.size.toByte()) + name + byteArrayOf(0x00, 0x50))
            val reply = ByteArray(4).also { input.readFully(it) }
            if (reply[1] != 0x00.toByte()) return@use false
            // The rest of the reply: the bound address, by its type, and the port.
            val skip = when (reply[3].toInt()) {
                0x01 -> 4
                0x04 -> 16
                0x03 -> input.readUnsignedByte()
                else -> return@use false
            }
            input.readFully(ByteArray(skip + 2))

            output.write("HEAD $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            val head = ByteArray(5).also { input.readFully(it) }
            String(head, Charsets.US_ASCII) == "HTTP/"
        }
    }.getOrDefault(false)
}
