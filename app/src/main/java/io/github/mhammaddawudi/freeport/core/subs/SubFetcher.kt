package io.github.mhammaddawudi.freeport.core.subs

import io.github.mhammaddawudi.freeport.core.configs.ShareLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.Base64

/**
 * Downloads a subscription the way V2Ray clients do: one GET, a client
 * User-Agent (providers answer an unknown one with a web page), and the
 * headers that carry the plan's name, the traffic left and how often to
 * update.
 */
object SubFetcher {

    data class Fetched(
        val links: List<ShareLink>,
        val title: String?,
        val usage: SubUsage?,
        val intervalHours: Int?,
    )

    /** True for an address worth treating as a subscription. */
    fun isSubscriptionUrl(text: String): Boolean {
        val trimmed = text.trim()
        if (!(trimmed.startsWith("https://") || trimmed.startsWith("http://"))) return false
        return runCatching { URL(trimmed).host.isNotBlank() }.getOrDefault(false) && !trimmed.contains(' ')
    }

    /**
     * Fetches [url] over the bare line first, then through [socksPort] (the
     * running session) when the bare line is filtered.
     */
    suspend fun fetch(url: String, socksPort: Int?): Result<Fetched> = withContext(Dispatchers.IO) {
        val direct = runCatching { get(url, null) }
        val result = if (direct.isSuccess || socksPort == null) direct else runCatching { get(url, socksPort) }
        result.mapCatching { fetched ->
            if (fetched.links.isEmpty()) throw IOException("no configs in the answer")
            fetched
        }
    }

    private fun get(url: String, socksPort: Int?): Fetched {
        val proxy = socksPort?.let { Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("127.0.0.1", it)) } ?: Proxy.NO_PROXY
        val connection = (URL(url.trim()).openConnection(proxy) as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "*/*")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            val body = connection.inputStream.use { input ->
                val bytes = input.readNBytesCompat(MAX_BYTES)
                String(bytes, Charsets.UTF_8)
            }
            return Fetched(
                links = ShareLink.parseAll(body),
                title = title(connection.getHeaderField("profile-title")),
                usage = SubUsage.parse(connection.getHeaderField("subscription-userinfo")),
                intervalHours = connection.getHeaderField("profile-update-interval")?.trim()?.toIntOrNull()?.coerceIn(1, 168),
            )
        } finally {
            connection.disconnect()
        }
    }

    /** `profile-title` is plain, or `base64:` and the name encoded. */
    private fun title(header: String?): String? {
        val value = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val decoded = if (value.startsWith("base64:")) {
            runCatching { String(Base64.getDecoder().decode(value.removePrefix("base64:").trim()), Charsets.UTF_8) }.getOrNull()
        } else {
            value
        }
        return decoded?.trim()?.takeIf { it.isNotEmpty() }?.take(60)
    }

    /** InputStream.readNBytes is Android 13+; this reads at most [limit] bytes on any version. */
    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (out.size() < limit) {
            val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private const val USER_AGENT = "v2rayNG/1.10.5"
    private const val TIMEOUT_MS = 15_000
    private const val MAX_BYTES = 4 * 1024 * 1024
}
