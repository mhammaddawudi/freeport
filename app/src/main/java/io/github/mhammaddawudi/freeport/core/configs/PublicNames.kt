package io.github.mhammaddawudi.freeport.core.configs

import io.github.mhammaddawudi.freeport.core.subs.UserConfig

/**
 * What the app's own configs are called: "Freeport 3 🇩🇪", never the label
 * they came with, which often carries a channel's advert or a stranger's name.
 * The flag is the server's country, read from that label when it says so.
 */
object PublicNames {

    /** [id] names the config for a pick without giving its link away. */
    data class Listed(val name: String, val delayMs: Long, val kbps: Long, val id: String = "")

    fun idOf(link: ShareLink): String = ShareLink.hashOf(link.key)

    fun of(index: Int, link: ShareLink): String =
        listOf("Freeport ${index + 1}", flagOf(UserConfig.nameOf(link))).filter { it.isNotEmpty() }.joinToString(" ")

    /** The flag in [label], or one built from a country it names; empty when it names none. */
    fun flagOf(label: String): String {
        val points = label.codePoints().toArray()
        for (i in 0 until points.size - 1) {
            if (points[i] in REGIONAL && points[i + 1] in REGIONAL) {
                return String(intArrayOf(points[i], points[i + 1]), 0, 2)
            }
        }
        val words = label.lowercase().split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
        val code = words.firstNotNullOfOrNull { NAMES[it] }
            ?: words.firstOrNull { it.length == 2 && it.uppercase() in CODES }?.uppercase()
            ?: return ""
        return flag(code)
    }

    private fun flag(code: String): String =
        String(code.uppercase().map { 0x1F1E6 + (it - 'A') }.toIntArray(), 0, 2)

    private val REGIONAL = 0x1F1E6..0x1F1FF

    private val NAMES = mapOf(
        "germany" to "DE", "deutschland" to "DE", "netherlands" to "NL", "holland" to "NL",
        "france" to "FR", "finland" to "FI", "sweden" to "SE", "england" to "GB", "uk" to "GB",
        "britain" to "GB", "usa" to "US", "america" to "US", "canada" to "CA", "turkey" to "TR",
        "turkiye" to "TR", "russia" to "RU", "japan" to "JP", "singapore" to "SG", "poland" to "PL",
        "austria" to "AT", "switzerland" to "CH", "italy" to "IT", "spain" to "ES", "romania" to "RO",
        "hungary" to "HU", "czech" to "CZ", "latvia" to "LV", "lithuania" to "LT", "estonia" to "EE",
        "armenia" to "AM", "georgia" to "GE", "uae" to "AE", "emirates" to "AE", "india" to "IN",
        "hongkong" to "HK", "korea" to "KR", "australia" to "AU", "brazil" to "BR", "norway" to "NO",
        "denmark" to "DK", "ireland" to "IE", "belgium" to "BE", "bulgaria" to "BG", "ukraine" to "UA",
        "kazakhstan" to "KZ", "israel" to "IL", "cyprus" to "CY", "moldova" to "MD", "serbia" to "RS",
    )

    private val CODES = setOf(
        "DE", "NL", "FR", "FI", "SE", "GB", "US", "CA", "TR", "RU", "JP", "SG", "PL", "AT", "CH",
        "IT", "ES", "RO", "HU", "CZ", "LV", "LT", "EE", "AM", "AE", "HK", "KR", "AU", "NO", "DK",
        "IE", "BE", "BG", "UA", "KZ", "CY", "MD", "RS",
    )
}
