package io.github.mhammaddawudi.freeport.diagnosis

import org.junit.Assert.assertEquals
import org.junit.Test

class SampleTest {

    @Test
    fun aLineHeldDownAfterAFastStartShowsBothRates() {
        // 1 MB/s for two seconds, then 100 KB/s for three: shaping that catches up.
        val fast = List(4) { 512L * 1024 }
        val slow = List(6) { 50L * 1024 }
        val sample = Sample(fast + slow, firstByteMs = 300)
        assertEquals(1024, sample.earlyKbps)
        assertEquals(100, sample.lateKbps)
        assertEquals((4 * 512 + 6 * 50) * 1000L / 5000, sample.kbps)
    }

    @Test
    fun stallsAreCountedAndTheLongestFound() {
        val sample = Sample(listOf(9L, 0, 0, 9, 0, 0, 0, 9), firstByteMs = 0)
        assertEquals(5, sample.stalls)
        assertEquals(1_500, sample.longestStallMs)
    }

    @Test
    fun nothingAfterTheFirstByteIsZeroNotAnError() {
        assertEquals(0, Sample(emptyList(), 0).kbps)
    }
}

/** DIAG_LIVE_SOCKS=1819 ./gradlew :app:testReleaseUnitTest --tests '*DownloadLiveTest*' */
class DownloadLiveTest {
    @Test
    fun throughALocalSocksProxy() {
        val port = System.getenv("DIAG_LIVE_SOCKS")?.toIntOrNull() ?: return
        Download.clock = { System.nanoTime() / 1_000_000 }
        kotlinx.coroutines.runBlocking {
            for (url in listOf(Download.CLOUDFLARE, Download.GOOGLE)) {
                val sample = Download.sample(port, url, 6_000)
                println("LIVE $url -> ${describe(sample)}")
                org.junit.Assert.assertNotNull(url, sample)
            }
        }
    }
}
