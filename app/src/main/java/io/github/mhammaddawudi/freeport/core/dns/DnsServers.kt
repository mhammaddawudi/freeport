package io.github.mhammaddawudi.freeport.core.dns

import android.content.Context
import io.github.mhammaddawudi.freeport.core.CoreLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

/**
 * The DNS tab's servers: the public list the app ships with, replaced by the
 * newest copy whenever a session is up, and those the person added.
 */
class DnsServers(private val context: Context) {
    private val prefs = context.getSharedPreferences("freeport.dns", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(load())
    val state: StateFlow<DnsState> = _state.asStateFlow()

    /** Adds every new server in [text]; answers how many there were. */
    @Synchronized
    fun add(text: String): Int {
        val known = _state.value.own.map { it.id }.toSet()
        val fresh = DnsServer.parseAll(text).filterNot { it.id in known }
        if (fresh.isNotEmpty()) save(_state.value.copy(own = _state.value.own + fresh))
        return fresh.size
    }

    @Synchronized
    fun remove(id: String) = _state.value.let { now ->
        save(now.copy(own = now.own.filterNot { it.id == id }, selected = now.selected.takeUnless { it == id }))
    }

    @Synchronized
    fun select(id: String?) = save(_state.value.copy(selected = id))

    /** Fetches the public list through the session on [socksPort]. A failure keeps the list there is. */
    fun refresh(socksPort: Int) {
        val servers = SOURCES.firstNotNullOfOrNull { url ->
            runCatching { DnsServer.parseAll(fetch(url, socksPort)) }.getOrNull()?.takeIf { it.isNotEmpty() }
        }?.take(MAX_PUBLIC) ?: return
        synchronized(this) {
            if (servers == _state.value.public) return
            save(_state.value.copy(public = servers))
        }
        CoreLog.info("[*] dns: the public list has ${servers.size} servers")
    }

    private fun save(next: DnsState) {
        prefs.edit()
            .putString(PUBLIC, next.public.joinToString("\n") { it.line })
            .putString(OWN, next.own.joinToString("\n") { it.line })
            .putString(SELECTED, next.selected)
            .apply()
        _state.value = next
    }

    private fun load(): DnsState {
        val shipped = runCatching { context.assets.open(LIST).bufferedReader().use { it.readText() } }.getOrDefault("")
        // A list fetched by an older version must not hide servers this one ships.
        val stored = DnsServer.parseAll(prefs.getString(PUBLIC, null).orEmpty())
        return DnsState(
            public = (stored + DnsServer.parseAll(shipped)).distinctBy { it.id }.take(MAX_PUBLIC),
            own = DnsServer.parseAll(prefs.getString(OWN, null).orEmpty()),
            selected = prefs.getString(SELECTED, null),
        )
    }

    private fun fetch(url: String, socksPort: Int): String {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("127.0.0.1", socksPort))
        val connection = (URL(url).openConnection(proxy) as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
        }
        try {
            check(connection.responseCode == 200) { "answered ${connection.responseCode}" }
            return connection.inputStream.use { String(it.readNBytesUpTo(MAX_LIST_BYTES)) }
        } finally {
            connection.disconnect()
        }
    }

    private fun java.io.InputStream.readNBytesUpTo(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(4096)
        while (out.size() < limit) {
            val got = read(chunk, 0, minOf(chunk.size, limit - out.size()))
            if (got < 0) break
            out.write(chunk, 0, got)
        }
        return out.toByteArray()
    }

    private companion object {
        const val LIST = "dns-servers.txt"
        const val PUBLIC = "public"
        const val OWN = "own"
        const val SELECTED = "selected"
        const val TIMEOUT_MS = 20_000
        const val MAX_PUBLIC = 40
        const val MAX_LIST_BYTES = 64 * 1024
        val SOURCES = listOf(
            "https://raw.githubusercontent.com/mhammaddawudi/freeport/main/dns/shared/$LIST",
            "https://cdn.jsdelivr.net/gh/mhammaddawudi/freeport@main/dns/shared/$LIST",
        )
    }
}
