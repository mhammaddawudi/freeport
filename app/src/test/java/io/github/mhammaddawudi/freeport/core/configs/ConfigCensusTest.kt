package io.github.mhammaddawudi.freeport.core.configs

import io.github.mhammaddawudi.freeport.BuildConfig
import io.github.mhammaddawudi.freeport.core.subs.UserConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The daily census the `configs` workflow runs: every config in the public
 * collections is knocked on and tested through Xray, and those that answer
 * are written to CENSUS_OUT, quickest first. The app fetches that short list
 * before the collections themselves. Runs only when CENSUS_OUT and XRAY_BIN are set.
 *
 * It also writes canada.txt and fastest.txt, two lists to paste into any
 * V2Ray client, led by what was found working inside Iran: Freeport's own
 * shared pool, then CoreForge's.
 */
class ConfigCensusTest {
    @Test
    fun census() = runBlocking {
        val out = System.getenv("CENSUS_OUT")?.let(::File)
        val binary = System.getenv("XRAY_BIN")?.let(::File)
        assumeTrue(out != null && binary?.canExecute() == true)
        val folder = Files.createTempDirectory("census").toFile()
        val tester = ConfigTester(Xray(binary!!, folder))
        // What Freeport users found working in Iran, best first, and CoreForge's Iran-tested list.
        val shared = download(listOf("${BuildConfig.EDGE_BOARD_URL}/v1/configs").filter { it.startsWith("https://") })
        val iran = ConfigFeed.IRAN_TESTED.firstNotNullOfOrNull { download(it.mirrors).takeIf(List<ShareLink>::isNotEmpty) }.orEmpty()
        println("census: ${shared.size} in the shared pool, ${iran.size} from CoreForge")
        val links = (ConfigFeed(folder, includeCensus = false).load() + shared).distinctBy { it.key }
        val open = tester.knock(links, links.size, KNOCK_BUDGET_MS)
        println("census: ${links.size} configs, ${open.size} servers answered")
        val working = open.chunked(BATCH).flatMap { tester.probe(it) }.sortedBy { it.delayMs }
        val healthy = working.take(KEEP)
        println("census: ${healthy.size} configs work")
        out!!.writeText(healthy.joinToString("\n") { it.link.raw } + "\n")

        val exits = working.map { it.link }.chunked(BATCH).flatMap { tester.exitCountries(it).entries }.associate { it.toPair() }
        println("census: ${exits.size} exits read, ${exits.values.count { it == "CA" }} in Canada")
        personalLists(shared, iran, working.map { it.link }, exits).forEach { (name, list) ->
            println("census: $name.txt, ${list.size} configs")
            File(out.parentFile, "$name.txt").writeText(list.joinToString("\n") { it.raw } + "\n")
        }
        // Every config in the collections, by hash: the shared pool takes reports of these only.
        File(out.parentFile, "known.txt").writeText(links.joinToString("\n") { ShareLink.hashOf(it.raw) } + "\n")
    }

    @Test
    fun personalListsLeadWithIranAndCheckTheExit() {
        fun link(n: Int, flag: String = "") =
            ShareLink.parse("trojan://p@10.0.0.$n:443?security=tls&sni=a.b#${java.net.URLEncoder.encode("$flag X $n", "UTF-8")}")!!
        val shared = listOf(link(1), link(2))
        val iran = listOf(link(3, CANADA), link(4))
        val census = listOf(link(5), link(4), link(2), link(1), link(3, CANADA))
        val exits = mapOf(link(1).key to "CA", link(5).key to "CA", link(4).key to "US", link(3, CANADA).key to "US")
        val lists = personalLists(shared, iran, census, exits, minCanada = 1)
        // Ours and CoreForge's in turn, then the rest of the census; only what is alive.
        assertEquals(listOf("10.0.0.1", "10.0.0.3", "10.0.0.2", "10.0.0.4", "10.0.0.5"), lists.getValue("fastest").map { it.host })
        // Canada by where the config really leaves, not by its label.
        assertEquals(listOf("10.0.0.1", "10.0.0.5"), lists.getValue("canada").map { it.host })
        // Too few checked exits: the Canadian labels from Iran's lists.
        assertEquals(listOf("10.0.0.3"), personalLists(shared, iran, census, emptyMap(), minCanada = 1).getValue("canada").map { it.host })
    }

    private companion object {
        const val CANADA = "🇨🇦"

        /**
         * "fastest": the shared pool and CoreForge in turn (both tested in
         * Iran), then the rest of the census quickest first, only what the
         * census found alive. "canada": the same order, only configs whose
         * exit was seen in Canada; with fewer than [minCanada] of those, the
         * ones Iran's lists label Canadian.
         */
        fun personalLists(
            shared: List<ShareLink>,
            iran: List<ShareLink>,
            census: List<ShareLink>,
            exits: Map<String, String>,
            minCanada: Int = 20,
        ): Map<String, List<ShareLink>> {
            val alive = census.map { it.key }.toSet()
            val iranOrder = ConfigFeed.interleave(shared, iran).distinctBy { it.key }
            val ranked = (iranOrder.filter { it.key in alive } + census).distinctBy { it.key }
            val canada = ranked.filter { exits[it.key] == "CA" }.takeIf { it.size >= minCanada }
                ?: iranOrder.filter { PublicNames.flagOf(UserConfig.nameOf(it)) == CANADA }
            return mapOf("canada" to canada.take(200), "fastest" to ranked.take(100))
        }

        fun download(urls: List<String>): List<ShareLink> =
            urls.firstNotNullOfOrNull { url -> runCatching { java.net.URL(url).readText() }.getOrNull()?.let(ShareLink::parseAll)?.takeIf { it.isNotEmpty() } }
                .orEmpty()

        const val KNOCK_BUDGET_MS = 180_000L
        const val BATCH = 200
        const val KEEP = 1_500
    }
}
