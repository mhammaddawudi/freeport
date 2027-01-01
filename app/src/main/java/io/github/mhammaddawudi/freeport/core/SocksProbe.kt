package io.github.mhammaddawudi.freeport.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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

    /**
     * Whether real data comes back from outside Cloudflare: [opensNeeded] new
     * connections to [OUTSIDE] answered, and one of Telegram's data centres.
     * More than one is asked for before a session starts: a tunnel filtered
     * in bursts lets one connection through and drops most others, so every
     * new reel waits. Returns as soon as enough answered, so a good tunnel
     * costs a round trip and a dead one [withinMs]. A single one starts with
     * two connections and adds the rest only when those are slow.
     */
    suspend fun healthy(port: Int, opensNeeded: Int = 1, withinMs: Int = HEALTHY_WITHIN_MS): Boolean {
        val answers = Channel<Pair<Boolean, Boolean>>(Channel.UNLIMITED)
        val hosts = if (opensNeeded > 1) OUTSIDE + OUTSIDE.first() else OUTSIDE
        // A scope of their own: a blocking read does not end with its
        // coroutine, and the answer must not wait for the slowest of them.
        val background = CoroutineScope(Dispatchers.IO)
        val holdBack = if (opensNeeded > 1) 0L else SECOND_WAVE_MS
        try {
            hosts.forEachIndexed { index, (host, path) ->
                background.launch {
                    if (index > 0) delay(holdBack)
                    answers.trySend(true to answers(port, host, path, withinMs))
                }
            }
            TELEGRAM_DCS.forEachIndexed { index, dc ->
                background.launch {
                    if (index > 0) delay(holdBack)
                    answers.trySend(false to carries(port, dc, withinMs))
                }
            }
            var sites = 0
            var telegram = false
            return withTimeoutOrNull(withinMs.toLong()) {
                repeat(hosts.size + TELEGRAM_DCS.size) {
                    val (site, ok) = answers.receive()
                    if (site && ok) sites++
                    if (!site && ok) telegram = true
                    if (sites >= opensNeeded && telegram) return@withTimeoutOrNull true
                }
                false
            } ?: false
        } finally {
            background.cancel()
        }
    }
    private const val SECOND_WAVE_MS = 1_500L

    /** How many new connections must open before Automatic trusts a tunnel, of the four it tries. */
    const val OPENS_NEEDED = 3
    const val HEALTHY_WITHIN_MS = 7_000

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
