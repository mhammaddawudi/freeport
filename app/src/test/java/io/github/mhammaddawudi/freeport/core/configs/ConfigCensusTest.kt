package io.github.mhammaddawudi.freeport.core.configs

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
 */
class ConfigCensusTest {
    @Test
    fun census() = runBlocking {
        val out = System.getenv("CENSUS_OUT")?.let(::File)
        val binary = System.getenv("XRAY_BIN")?.let(::File)
        assumeTrue(out != null && binary?.canExecute() == true)
        val folder = Files.createTempDirectory("census").toFile()
        val tester = ConfigTester(Xray(binary!!, folder))
        val links = ConfigFeed(folder, includeCensus = false).load()
        val open = tester.knock(links, links.size, KNOCK_BUDGET_MS)
        println("census: ${links.size} configs, ${open.size} servers answered")
        val working = open.chunked(BATCH).flatMap { tester.probe(it) }.sortedBy { it.delayMs }
        val healthy = working.take(KEEP)
        println("census: ${healthy.size} configs work")
        out!!.writeText(healthy.joinToString("\n") { it.link.raw } + "\n")
        // Two short lists for a V2Ray client: CoreForge's Iran-tested order, kept where the census found them alive.
        val iran = ConfigFeed.IRAN_TESTED.firstNotNullOfOrNull { source ->
            source.mirrors.firstNotNullOfOrNull { url -> runCatching { java.net.URL(url).readText() }.getOrNull() }
                ?.let(ShareLink::parseAll)?.takeIf { it.isNotEmpty() }
        }.orEmpty()
        val alive = working.map { it.link.key }.toSet()
        val lists = personalLists(iran, alive)
        lists.forEach { (name, links) ->
            println("census: $name.txt, ${links.size} configs")
            File(out.parentFile, "$name.txt").writeText(links.joinToString("\n") { it.raw } + "\n")
        }
        // Every config in the collections, by hash: the shared pool takes reports of these only.
        File(out.parentFile, "known.txt").writeText(links.joinToString("\n") { ShareLink.hashOf(it.raw) } + "\n")
    }

    @Test
    fun personalListsKeepOrderAndPreferAlive() {
        fun link(n: Int, flag: String) = ShareLink.parse("trojan://p@10.0.0.$n:443?security=tls&sni=a.b#${java.net.URLEncoder.encode("$flag CoreForge $n", "UTF-8")}")!!
        val ca = "\uD83C\uDDE8\uD83C\uDDE6"
        val us = "\uD83C\uDDFA\uD83C\uDDF8"
        val links = (1..30).map { link(it, if (it % 2 == 0) ca else us) }
        val alive = links.filter { it.host in setOf("10.0.0.2", "10.0.0.3", "10.0.0.4") }.map { it.key }.toSet()
        val lists = personalLists(links, alive, minAlive = 2)
        assertEquals(listOf("10.0.0.2", "10.0.0.4"), lists.getValue("canada").map { it.host })
        assertEquals(listOf("10.0.0.2", "10.0.0.3", "10.0.0.4"), lists.getValue("fastest").map { it.host })
        // Too few alive: the Iran-tested order alone.
        assertEquals(15, personalLists(links, emptySet(), minAlive = 2).getValue("canada").size)
    }

    private companion object {
        /**
         * "canada": the Canadian ones, "fastest": the head of the list, both in
         * CoreForge's order (quickest from Iran first), only the ones alive in
         * the census unless that leaves fewer than [minAlive].
         */
        fun personalLists(iran: List<ShareLink>, alive: Set<String>, minAlive: Int = 20): Map<String, List<ShareLink>> {
            fun preferAlive(links: List<ShareLink>) = links.filter { it.key in alive }.takeIf { it.size >= minAlive } ?: links
            val canada = iran.filter { PublicNames.flagOf(UserConfig.nameOf(it)) == "\uD83C\uDDE8\uD83C\uDDE6" }
            return mapOf("canada" to preferAlive(canada).take(200), "fastest" to preferAlive(iran).take(100))
        }


        const val KNOCK_BUDGET_MS = 180_000L
        const val BATCH = 200
        const val KEEP = 1_500
    }
}
