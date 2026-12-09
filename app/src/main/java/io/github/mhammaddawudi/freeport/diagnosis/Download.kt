package io.github.mhammaddawudi.freeport.diagnosis

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * One timed download, kept as a series of half-second slices so a line that
 * starts fast and is then held down shows as two different rates.
 */
data class Sample(val slices: List<Long>, val firstByteMs: Long) {
    val bytes: Long get() = slices.sum()

    /** Over the whole window, in KB/s. */
    val kbps: Long get() = rate(slices)

    /** The first two seconds after the first byte. */
    val earlyKbps: Long get() = rate(slices.take(EARLY_SLICES))

    /** The last three seconds: what is left once any shaping has caught up. */
    val lateKbps: Long get() = rate(slices.takeLast(LATE_SLICES))

    /** Half-seconds in which nothing at all arrived. */
    val stalls: Int get() = slices.count { it == 0L }

    /** The longest stretch with nothing arriving, in milliseconds. */
    val longestStallMs: Long get() {
        var longest = 0
        var run = 0
        for (slice in slices) {
            run = if (slice == 0L) run + 1 else 0
            longest = maxOf(longest, run)
        }
        return longest * SLICE_MS
    }

    private fun rate(part: List<Long>): Long =
        if (part.isEmpty()) 0 else part.sum() * 1000 / (part.size * SLICE_MS) / 1024

    companion object {
        const val SLICE_MS = 500L
        private const val EARLY_SLICES = 4
        private const val LATE_SLICES = 6
    }
}

object Download {

    /** Cloudflare refuses (403) anything over 100 MB. */
    const val CLOUDFLARE = "https://speed.cloudflare.com/__down?bytes=50000000"

    /** Google's own servers: outside Cloudflare, like Instagram's. */
    const val GOOGLE = "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip"

    /** Mirrors inside Iran, for what the line itself carries. */
    val DOMESTIC = listOf(
        "https://mirror.arvancloud.ir/ubuntu/ls-lR.gz",
        "https://mirror.iranserver.com/ubuntu/ls-lR.gz",
    )

    private const val CONNECT_TIMEOUT_MS = 8_000

    /** Why the last download that came back empty did, for the log. */
    @Volatile
    var lastFailure: String = ""

    /** Replaceable so the JVM tests, which have no SystemClock, can run it. */
    internal var clock: () -> Long = { SystemClock.elapsedRealtime() }

    /** Downloads [url] for [windowMs] through the SOCKS port, or straight out with null. */
    suspend fun sample(socksPort: Int?, url: String, windowMs: Long, timeoutMs: Int = CONNECT_TIMEOUT_MS): Sample? = withContext(Dispatchers.IO) {
        runCatching { fetch(socksPort, url, windowMs, timeoutMs) }
            .onFailure { lastFailure = "${it.javaClass.simpleName}: ${it.message}" }
            .getOrNull()
    }

    /** The same download on every port at once; null for a port that carried nothing. */
    suspend fun together(ports: List<Int>, url: String, windowMs: Long): List<Sample?> = coroutineScope {
        ports.map { port -> async { sample(port, url, windowMs) } }.awaitAll()
    }

    /**
     * HTTPS by hand over a socket so the name goes to the tunnel unresolved:
     * the phone's own DNS answers filtered names such as dl.google.com with
     * a blocked address, and the tunnel would then be asked to reach that.
     */
    private fun fetch(socksPort: Int?, url: String, windowMs: Long, timeoutMs: Int): Sample? {
        val target = URL(url)
        val host = target.host
        val opened = clock()
        val raw = if (socksPort != null) Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))) else Socket()
        raw.use {
            val address = if (socksPort != null) InetSocketAddress.createUnresolved(host, HTTPS) else InetSocketAddress(host, HTTPS)
            raw.connect(address, timeoutMs)
            raw.soTimeout = timeoutMs
            val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, HTTPS, true) as SSLSocket
            tls.use {
                // The handshake itself refuses a certificate that is not for the host.
                tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                tls.startHandshake()
                tls.outputStream.write(
                    "GET ${target.file} HTTP/1.1\r\nHost: $host\r\nUser-Agent: Freeport\r\nConnection: close\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII),
                )
                tls.outputStream.flush()
                val input = tls.inputStream
                if (!readHead(input)) return null
                // Short reads from here, so a stall shows as empty slices instead of ending the sample.
                raw.soTimeout = STALL_READ_MS
                tls.soTimeout = STALL_READ_MS
                return time(input, opened, windowMs)
            }
        }
    }

    /** Reads up to the end of the headers, byte by byte so none of the body is taken; true on a 200. */
    private fun readHead(input: InputStream): Boolean {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val byte = input.read()
            if (byte < 0 || head.length > MAX_HEAD) {
                lastFailure = "closed during the headers (${head.length} bytes)"
                return false
            }
            head.append(byte.toChar())
        }
        val statusLine = head.lineSequence().first()
        if (statusLine.split(' ').getOrNull(1) == "200") return true
        lastFailure = statusLine
        return false
    }

    private fun time(input: InputStream, opened: Long, windowMs: Long): Sample? {
        val buffer = ByteArray(32 * 1024)
        val slices = mutableListOf<Long>()
        var first = -1L
        var sliceStart = 0L
        var slice = 0L
        var deadline = Long.MAX_VALUE
        while (true) {
            val read = try {
                input.read(buffer)
            } catch (_: java.net.SocketTimeoutException) {
                0
            } catch (_: java.io.IOException) {
                -1
            }
            val now = clock()
            if (read < 0) break
            if (read == 0 && first < 0) {
                if (now - opened > windowMs) break
                continue
            }
            if (first < 0) {
                first = now
                sliceStart = now
                deadline = now + windowMs
            }
            while (now - sliceStart >= Sample.SLICE_MS) {
                slices += slice
                slice = 0
                sliceStart += Sample.SLICE_MS
            }
            slice += read
            if (now >= deadline) break
        }
        if (first < 0) {
            lastFailure = "no body"
            return null
        }
        slices += slice
        return Sample(slices, first - opened)
    }

    private const val HTTPS = 443
    private const val MAX_HEAD = 16 * 1024
    private const val STALL_READ_MS = 250
}
