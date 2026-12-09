package io.github.mhammaddawudi.freeport.core

import android.content.Context
import android.content.SharedPreferences
import io.github.mhammaddawudi.freeport.data.NoizeProfile
import io.github.mhammaddawudi.freeport.data.Protocol

/**
 * Learns, per network, which protocol and per-tunnel settings carry the most.
 *
 * Every session's speed is already measured once it connects; the tuner
 * keeps those numbers by network, protocol and noize profile. When a
 * network has not shown a good speed yet, the next connection tries a
 * profile it has not measured (lighter ones first, since obfuscation costs
 * speed); once one is good, or all are measured, the fastest is used.
 * A profile that failed to connect counts as zero, so it is not tried again
 * until its measurement goes stale.
 */
class Tuner(
    private val store: TuningStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /** Folds a session's measured speed into what is known. Zero records a failure. */
    fun record(network: String, protocol: Protocol, recipe: Recipe, kbps: Long) {
        val key = key(network, protocol, recipe)
        val known = read(key)
        // One failure halves a speed seen before rather than erasing it: a
        // moment without signal should not bury what works on this network.
        val blended = when {
            known == null || known.kbps == 0L -> kbps
            kbps == 0L -> known.kbps / 2
            else -> (known.kbps + kbps) / 2
        }
        store.put(key, "$blended,${clock()}")
        // The outcome of the latest try, apart from the blended speed: a
        // profile that carried last week and stalls now is stalled now.
        store.put("$key#last", "${if (kbps == 0L) "fail" else "ok"},${clock()}")
    }

    /** Whether the latest try of [recipe] here failed, within the failure memory. */
    private fun stalled(network: String, protocol: Protocol, recipe: Recipe): Boolean {
        val parts = store.get("${key(network, protocol, recipe)}#last")?.split(',') ?: return false
        val at = parts.getOrNull(1)?.toLongOrNull() ?: return false
        return parts[0] == "fail" && clock() - at < FAILURE_TTL_MS
    }

    /** The recipe to connect [protocol] with on [network]. */
    fun recipeFor(network: String, protocol: Protocol, preferred: NoizeProfile): Recipe {
        val tries = recipes(protocol, preferred)
        if (tries.isEmpty()) return Recipe(preferred)
        val measured = tries.associateWith { read(key(network, protocol, it)) }
        val best = measured.entries.filter { it.value != null }.maxByOrNull { it.value!!.kbps }
        if (best != null && best.value!!.kbps >= GOOD_KBPS) return best.key
        // Lighter obfuscation is only worth a look once the protocol is known
        // to get through here; before that it is the likeliest to be blocked.
        val works = best != null && best.value!!.kbps > 0
        // Nothing has carried yet on this network, or the profile in use just
        // stalled: the disguise steps up one level after each failure, never
        // down, and stays on the first level whose latest try got through.
        val steps = ladder(protocol, preferred)
        if (!works || stalled(network, protocol, steps.first())) {
            return steps.firstOrNull { !stalled(network, protocol, it) && read(key(network, protocol, it))?.kbps != 0L }
                ?: steps.first()
        }
        val open = if (works) tries else tries.filter { it.noize == tries.first().noize }
        return open.firstOrNull { measured[it] == null } ?: best?.key?.takeIf { works } ?: tries.first()
    }

    /**
     * How fast [protocol] has been on [network] at its best, or null when it
     * has not been measured. Automatic ranks what answered its scan by this.
     */
    fun speedOf(network: String, protocol: Protocol): Long? =
        everyRecipe(protocol)
            .mapNotNull { read(key(network, protocol, it))?.kbps }.maxOrNull()

    /**
     * What [protocol] delivered on [network] within the last [withinMs]: the
     * line changes with the hour (WireGuard can beat MASQUE in the evening and
     * lose to it at noon), so Automatic ranks by this before the long memory.
     */
    fun recentSpeedOf(network: String, protocol: Protocol, withinMs: Long = RECENT_MS): Long? {
        val now = clock()
        return everyRecipe(protocol)
            .mapNotNull { read(key(network, protocol, it))?.takeIf { entry -> now - entry.at < withinMs }?.kbps }
            .maxOrNull()
    }

    private fun read(key: String): Entry? {
        val parts = store.get(key)?.split(',') ?: return null
        val kbps = parts.getOrNull(0)?.toLongOrNull() ?: return null
        val at = parts.getOrNull(1)?.toLongOrNull() ?: return null
        return Entry(kbps, at).takeIf { clock() - at < if (kbps == 0L) FAILURE_TTL_MS else TTL_MS }
    }

    private fun key(network: String, protocol: Protocol, recipe: Recipe) = "$network/${protocol.id}/${recipe.id}"

    private data class Entry(val kbps: Long, val at: Long)

    companion object {
        /** Fast enough that looking for better is not worth a slower connection. */
        const val GOOD_KBPS = 1_500L

        /** Profiles worth measuring after the protocol's own default, lightest first. */
        private val EXPLORE = listOf(NoizeProfile.Off, NoizeProfile.Light)

        /** A larger MASQUE packet for HTTP/3: less overhead where the path carries it. */
        const val WIDE_H3_MTU = 1350

        /**
         * What is worth measuring for [protocol], the preferred profile first.
         * Only what changes the tunnel's speed and is read per tunnel: the
         * obfuscation, and for HTTP/3 the packet size. WireGuard's packet
         * mode is not among them, since the speed probe always takes the
         * SOCKS path and could not tell the two apart.
         */
        fun recipes(protocol: Protocol, preferred: NoizeProfile): List<Recipe> {
            val profiles = protocol.noizeProfiles
            if (profiles.isEmpty()) return emptyList()
            val first = if (preferred in profiles) preferred else profiles.first()
            // Plain WireGuard is fingerprinted where it is filtered at all, so
            // it keeps its disguise; only MASQUE has lighter profiles to try.
            val explore = if (protocol == Protocol.WireGuard) emptyList() else EXPLORE
            val noizes = (listOf(first) + explore.filter { it in profiles }).distinct()
            val wide = if (protocol == Protocol.MasqueH3) listOf(Recipe(first, WIDE_H3_MTU)) else emptyList()
            // HTTP/2 always splits its ClientHello: Iranian filters read the
            // server name and hold a recognised tunnel to ~140 KB/s by day
            // (7–140 KB/s plain against 300–650 split, MCI, 2026-12-09); at
            // night it costs nothing, since only the handshake is split.
            val split = protocol == Protocol.MasqueH2
            return noizes.map { Recipe(it, fragment = split) } + wide
        }

        /** Smaller MASQUE packets, for paths that drop full-size ones after the handshake. */
        const val NARROW_H3_MTU = 1200
        const val NARROW_H2_MTU = 1280

        /** Disguises from lightest to heaviest; a step up is only ever to a heavier one. */
        private val STRENGTH = listOf(
            NoizeProfile.Off, NoizeProfile.Light, NoizeProfile.Amnezia, NoizeProfile.Balanced,
            NoizeProfile.Firewall, NoizeProfile.Aggressive, NoizeProfile.Gfw,
        )

        private fun strength(noize: NoizeProfile) = STRENGTH.indexOf(noize).coerceAtLeast(0)

        /**
         * What to try, in order, when the profile in use gets through the
         * handshake and then carries nothing: heavier disguises, a split
         * ClientHello for HTTP/2, and smaller packets for MASQUE.
         */
        fun ladder(protocol: Protocol, preferred: NoizeProfile): List<Recipe> {
            val profiles = protocol.noizeProfiles
            if (profiles.isEmpty()) return listOf(Recipe(preferred))
            val first = if (preferred in profiles) preferred else profiles.first()
            val split = protocol == Protocol.MasqueH2
            val narrow = when (protocol) {
                Protocol.MasqueH2 -> NARROW_H2_MTU
                Protocol.MasqueH3 -> NARROW_H3_MTU
                else -> 0
            }
            val heavier = profiles.filter { strength(it) > strength(first) }.sortedBy { strength(it) }
            return (listOf(first) + heavier).flatMap { noize ->
                listOfNotNull(
                    Recipe(noize, fragment = split),
                    if (narrow > 0) Recipe(noize, narrow, fragment = split) else null,
                )
            }
        }

        /** Everything the tuner may have measured for [protocol]. */
        private fun everyRecipe(protocol: Protocol): Set<Recipe> =
            protocol.noizeProfiles.flatMap { recipes(protocol, it) + ladder(protocol, it) }.toSet()

        private const val TTL_MS = 7L * 24 * 60 * 60 * 1000

        /** How far back a measurement still says how the line is now. */
        const val RECENT_MS = 3L * 60 * 60 * 1000
        private const val FAILURE_TTL_MS = 6L * 60 * 60 * 1000
    }
}

/** One combination of per-tunnel settings, measured on its own. */
data class Recipe(val noize: NoizeProfile, val masqueMtu: Int = 0, val fragment: Boolean = false) {
    /** The base recipe keeps the bare profile name, as earlier versions stored it. */
    val id: String get() = noize.wire + (if (masqueMtu > 0) "+mtu$masqueMtu" else "") + (if (fragment) "+frag" else "")
}

interface TuningStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
}

class MemoryTuningStore : TuningStore {
    private val values = HashMap<String, String>()
    override fun get(key: String): String? = synchronized(values) { values[key] }
    override fun put(key: String, value: String) { synchronized(values) { values[key] = value } }
}

class PrefsTuningStore(context: Context) : TuningStore {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("tuning", Context.MODE_PRIVATE)
    override fun get(key: String): String? = prefs.getString(key, null)
    override fun put(key: String, value: String) { prefs.edit().putString(key, value).apply() }
}
