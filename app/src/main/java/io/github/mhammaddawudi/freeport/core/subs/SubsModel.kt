package io.github.mhammaddawudi.freeport.core.subs

import io.github.mhammaddawudi.freeport.core.configs.ShareLink
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder

/** What a provider says is left on a subscription, from its `subscription-userinfo` header. */
data class SubUsage(val upload: Long, val download: Long, val total: Long, val expire: Long) {
    val used: Long get() = upload + download

    fun toJson(): JSONObject = JSONObject().put("up", upload).put("down", download).put("total", total).put("expire", expire)

    companion object {
        fun fromJson(json: JSONObject?): SubUsage? = json?.let {
            SubUsage(it.optLong("up"), it.optLong("down"), it.optLong("total"), it.optLong("expire"))
        }

        /** `upload=1; download=2; total=3; expire=4`, any order, any part missing. */
        fun parse(header: String?): SubUsage? {
            if (header.isNullOrBlank()) return null
            val parts = header.split(';').mapNotNull { pair ->
                val key = pair.substringBefore('=').trim().lowercase()
                val value = pair.substringAfter('=', "").trim().toDoubleOrNull()?.toLong() ?: return@mapNotNull null
                key to value
            }.toMap()
            if (parts.isEmpty()) return null
            return SubUsage(parts["upload"] ?: 0, parts["download"] ?: 0, parts["total"] ?: 0, parts["expire"] ?: 0)
        }
    }
}

/** A subscription link the user added; its configs are fetched from [url]. */
data class Subscription(
    val id: String,
    val name: String,
    val url: String,
    val autoUpdate: Boolean = true,
    val intervalHours: Int = DEFAULT_INTERVAL_HOURS,
    val updatedAt: Long = 0,
    val usage: SubUsage? = null,
    val error: String? = null,
) {
    fun isDue(now: Long): Boolean = autoUpdate && now - updatedAt >= intervalHours * 3_600_000L

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("url", url).put("auto", autoUpdate)
        .put("interval", intervalHours).put("updated", updatedAt)
        .put("usage", usage?.toJson()).put("error", error)

    companion object {
        const val DEFAULT_INTERVAL_HOURS = 12

        fun fromJson(json: JSONObject): Subscription = Subscription(
            id = json.getString("id"),
            name = json.optString("name"),
            url = json.getString("url"),
            autoUpdate = json.optBoolean("auto", true),
            intervalHours = json.optInt("interval", DEFAULT_INTERVAL_HOURS).coerceIn(1, 168),
            updatedAt = json.optLong("updated"),
            usage = SubUsage.fromJson(json.optJSONObject("usage")),
            error = json.optString("error").takeIf { it.isNotEmpty() && it != "null" },
        )
    }
}

/**
 * One config of the user's: its share link, where it came from, and the
 * last test. [delayMs] is null before any test and [FAILED] when it did not
 * answer.
 */
data class UserConfig(
    val raw: String,
    val name: String,
    /** A subscription's id, or [MANUAL]. */
    val source: String,
    val delayMs: Long? = null,
    val kbps: Long? = null,
    val testedAt: Long = 0,
) {
    val link: ShareLink? by lazy { ShareLink.parse(raw) }
    val key: String get() = link?.key ?: raw
    val failed: Boolean get() = delayMs == FAILED
    val works: Boolean get() = delayMs != null && delayMs >= 0

    fun toJson(): JSONObject = JSONObject()
        .put("raw", raw).put("name", name).put("source", source)
        .put("delay", delayMs).put("kbps", kbps).put("tested", testedAt)

    companion object {
        const val MANUAL = "manual"
        const val FAILED = -1L

        fun fromJson(json: JSONObject): UserConfig = UserConfig(
            raw = json.getString("raw"),
            name = json.optString("name"),
            source = json.optString("source", MANUAL),
            delayMs = if (json.isNull("delay") || !json.has("delay")) null else json.getLong("delay"),
            kbps = if (json.isNull("kbps") || !json.has("kbps")) null else json.getLong("kbps"),
            testedAt = json.optLong("tested"),
        )

        /** A config from [link], named by its `#fragment` (or VMess `ps`), else by its server. */
        fun of(link: ShareLink, source: String): UserConfig = UserConfig(link.raw, nameOf(link), source)

        fun nameOf(link: ShareLink): String {
            val fragment = link.raw.substringAfter('#', "").takeIf { it.isNotBlank() }
                ?.let { runCatching { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.getOrDefault(it) }
            val vmess = if (link.kind == ShareLink.Kind.Vmess) {
                runCatching {
                    ShareLink.decodeBase64(link.raw.removePrefix("vmess://").substringBefore('#'))
                        ?.let { JSONObject(it).optString("ps") }
                }.getOrNull()
            } else {
                null
            }
            return (fragment ?: vmess)?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_NAME)
                ?: "${link.host}:${link.port}"
        }

        private const val MAX_NAME = 60
    }
}

/** Everything the Configs tab shows. */
data class SubsState(
    val subscriptions: List<Subscription> = emptyList(),
    val configs: List<UserConfig> = emptyList(),
    /** The chosen config's key; null lets the fastest tested one carry the session. */
    val selected: String? = null,
    /** Subscriptions being fetched, by id. */
    val updating: Set<String> = emptySet(),
    /** Configs being tested, by key. */
    val testing: Set<String> = emptySet(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("subs", JSONArray().apply { subscriptions.forEach { put(it.toJson()) } })
        .put("configs", JSONArray().apply { configs.forEach { put(it.toJson()) } })
        .put("selected", selected)

    companion object {
        fun fromJson(json: JSONObject): SubsState {
            val subs = json.optJSONArray("subs") ?: JSONArray()
            val configs = json.optJSONArray("configs") ?: JSONArray()
            return SubsState(
                subscriptions = (0 until subs.length()).mapNotNull { runCatching { Subscription.fromJson(subs.getJSONObject(it)) }.getOrNull() },
                configs = (0 until configs.length()).mapNotNull { runCatching { UserConfig.fromJson(configs.getJSONObject(it)) }.getOrNull() },
                selected = json.optString("selected").takeIf { it.isNotEmpty() && it != "null" },
            )
        }
    }
}
