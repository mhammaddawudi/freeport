package io.github.mhammaddawudi.freeport.core.dns

import org.json.JSONObject
import java.util.Base64

/** A server that carries connections inside DNS: the zone it answers for, and the key that proves an answer is its own. */
data class DnsServer(val zone: String, val key: String, val name: String) {
    val id: String get() = zone

    /** The one-line form the list file, the store and the client share. */
    val line: String get() = "$zone $key $name"

    companion object {
        private val ZONE = Regex("([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z0-9-]{2,63}")
        private val LINK = Regex("soar://[A-Za-z0-9+/=_-]+", RegexOption.IGNORE_CASE)
        private const val KEY_BYTES = 32
        private const val MAX_ZONE = 200
        private const val MAX_NAME = 60

        /** Every server in [text]: links anywhere in it, and lines of "domain key name". */
        fun parseAll(text: String): List<DnsServer> {
            val linked = LINK.findAll(text).mapNotNull { fromLink(it.value) }
            val written = text.lineSequence().filterNot { it.trimStart().startsWith("#") || "://" in it }.mapNotNull(::fromLine)
            return (linked + written).distinctBy { it.id }.toList()
        }

        private fun fromLine(line: String): DnsServer? {
            val parts = line.trim().split(Regex("\\s+"), limit = 3)
            return if (parts.size < 2) null else of(parts[0], parts[1], parts.getOrElse(2) { "" })
        }

        private fun fromLink(link: String): DnsServer? = runCatching {
            val profile = JSONObject(String(decode(link.substringAfter("://")))).getJSONObject("profile")
            val server = profile.getJSONObject("server")
            of(server.getString("domain"), server.getString("public_key"), profile.optString("name"))
        }.getOrNull()

        private fun of(zone: String, key: String, name: String): DnsServer? {
            val clean = zone.trim().trimEnd('.').lowercase()
            if (clean.length > MAX_ZONE || !ZONE.matches(clean)) return null
            val bytes = runCatching { decode(key) }.getOrNull()?.takeIf { it.size == KEY_BYTES } ?: return null
            val shown = name.filterNot { it.isISOControl() }.trim().take(MAX_NAME)
            return DnsServer(clean, Base64.getEncoder().encodeToString(bytes), shown.ifEmpty { clean })
        }

        /** Both alphabets, padded or not: links are copied out of all sorts of apps. */
        private fun decode(text: String): ByteArray =
            Base64.getDecoder().decode(text.trim().trimEnd('=').replace('-', '+').replace('_', '/'))
    }
}

/** What the DNS tab shows. [selected] is a server's id, or null for the first that answers. */
data class DnsState(
    val public: List<DnsServer> = emptyList(),
    val own: List<DnsServer> = emptyList(),
    val selected: String? = null,
) {
    /** The servers to connect to, the person's own before the public ones. */
    fun toTry(): List<DnsServer> {
        val all = (own + public).distinctBy { it.id }
        return all.filter { it.id == selected }.ifEmpty { all }
    }
}

/** How far a scan of the resolvers is: how many questions were asked of how many, and how many resolvers passed. */
data class DnsScan(val done: Int, val total: Int, val found: Int, val running: Boolean = true) {
    val fraction: Float get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f

    companion object {
        /** Reads the client's "scan done total found"; null for any other line. */
        fun parse(line: String): DnsScan? {
            val parts = line.split(' ')
            if (parts.size != 4 || parts[0] != "scan") return null
            val numbers = parts.drop(1).map { it.toIntOrNull() ?: return null }
            return DnsScan(numbers[0], numbers[1], numbers[2])
        }
    }
}
