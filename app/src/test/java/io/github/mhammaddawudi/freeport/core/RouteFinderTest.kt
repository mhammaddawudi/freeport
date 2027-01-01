package io.github.mhammaddawudi.freeport.core

import io.github.mhammaddawudi.freeport.data.Protocol
import io.github.mhammaddawudi.freeport.data.WarpSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

class RouteFinderTest {

    /** A line on which [scans] says how long each protocol's scan takes, and [up] how long an edge's tunnel does. */
    private class Line(
        val scans: Map<Protocol, Long> = emptyMap(),
        val up: (Protocol, Endpoint) -> Long? = { _, _ -> 50L },
    ) : WarpCore {
        val open = ConcurrentHashMap<Long, WarpSettings>()
        val scanned = CopyOnWriteArrayList<Protocol>()
        private val upIn = ConcurrentHashMap<Long, Long>()
        private val ids = AtomicLong()

        override suspend fun applyEnvironment(settings: WarpSettings) = Unit
        override suspend fun version(): String? = null
        override suspend fun openIdentity(path: String, transport: String) = CoreResult.Err("unused")
        override suspend fun scan(
            identity: Identity,
            settings: WarpSettings,
            excluded: Set<String>,
            onRunnersUp: (List<Endpoint>) -> Unit,
            onProgress: (ScanProgress) -> Unit,
        ): CoreResult<Endpoint> {
            scanned += settings.protocol
            delay(scans[settings.protocol] ?: 60_000)
            val fresh = (1..9).map { Endpoint("10.0.0.$it", settings.protocol.defaultPort, 30) }.first { it.socket !in excluded }
            return CoreResult.Ok(fresh)
        }
        override suspend fun startTunnel(identity: Identity, endpoint: Endpoint, settings: WarpSettings): CoreResult<JobHandle> {
            val id = ids.incrementAndGet()
            assertTrue("one tunnel per identity", open.values.none { it.protocol.transport == settings.protocol.transport })
            open[id] = settings
            up(settings.protocol, endpoint)?.let { upIn[id] = it }
            return CoreResult.Ok(JobHandle(id))
        }
        override fun attachTun(job: JobHandle, fd: Int) = false
        override suspend fun startManaged(settings: WarpSettings, configDir: String) = CoreResult.Err("unused")
        override suspend fun awaitProxyReady(job: JobHandle, settings: WarpSettings, timeoutMs: Long): String? {
            val wait = upIn[job.id] ?: run {
                delay(timeoutMs)
                return "not up"
            }
            delay(wait)
            return null
        }
        override suspend fun awaitProxyClosed(settings: WarpSettings, timeoutMs: Long) = true
        override suspend fun carries(port: Int) = true
        override suspend fun stopTunnel(job: JobHandle) {
            open.remove(job.id)
        }
        override suspend fun pollJob(job: JobHandle) = JobState.Running
        override suspend fun closeIdentity(identity: Identity) = Unit
    }

    private class Psiphon(private val upMs: Long) : DirectTunnel {
        @Volatile var running = false
        @Volatile var started = false
        override val name = "Psiphon"
        override val isAvailable = true
        override val health = PsiphonRelay.Health.Up
        override suspend fun open(socksPort: Int, timeoutMs: Long): String? {
            started = true
            running = true
            delay(upMs)
            return null
        }
        override fun close() {
            running = false
        }
    }

    private object Quiet : RouteFinder.Events {
        override suspend fun identity(settings: WarpSettings, spare: Boolean): CoreResult<Identity> =
            CoreResult.Ok(Identity(1, "", "172.16.0.2", "", "", ""))
        override fun answered(settings: WarpSettings, endpoint: Endpoint) = Unit
        override fun silent(settings: WarpSettings, message: String) = Unit
        override fun foundMore(settings: WarpSettings, endpoints: List<Endpoint>) = Unit
        override fun failed(settings: WarpSettings, endpoint: Endpoint, failure: RouteFinder.Failure, reason: String) = Unit
    }

    private val scope = CoroutineScope(Dispatchers.Default)
    private val all = listOf(Protocol.MasqueH2, Protocol.MasqueH3, Protocol.WireGuard).map { WarpSettings(protocol = it) }

    private fun finder(line: Line, psiphon: Psiphon? = null, healthy: suspend (Int, Int) -> Boolean = { _, _ -> true }) = RouteFinder(
        line, scope, Quiet, psiphon?.let { mapOf(Protocol.Psiphon to it) }.orEmpty(), healthy = healthy, hasIpv6 = { false },
    )

    @Test
    fun `an edge that worked before connects without a scan`() = runBlocking {
        val line = Line()
        val known = Endpoint("1.1.1.1", 443, 20, "chatgpt.com")
        val route = finder(line).find(RouteSearch(all, known = listOf(all[0] to known), viaAuto = true))
        assertEquals(known, route?.endpoint)
        assertTrue("the line was left alone", line.scanned.isEmpty())
    }

    @Test
    fun `where UDP is dead the protocol that gets through wins at once`() = runBlocking {
        val line = Line(scans = mapOf(Protocol.MasqueH2 to 100L, Protocol.WireGuard to 50L), up = { protocol, _ -> 50L.takeIf { protocol.isTcp } })
        val started = System.nanoTime()
        val route = finder(line).find(RouteSearch(all, viaAuto = true))
        assertEquals(Protocol.MasqueH2, route?.settings?.protocol)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 1_500)
        delay(300)
        assertEquals("only the winner is left open", listOf(Protocol.MasqueH2), line.open.values.map { it.protocol })
    }

    @Test
    fun `an edge that carries nothing is replaced by another`() = runBlocking {
        val line = Line(scans = mapOf(Protocol.MasqueH2 to 20L))
        var checks = 0
        val route = finder(line, healthy = { _, _ -> ++checks > 1 }).find(RouteSearch(all.take(1), viaAuto = true))
        assertEquals("10.0.0.2", route?.endpoint?.ip)
        assertEquals(1, line.open.size)
    }

    @Test
    fun `Psiphon takes over where WARP does not come up`() = runBlocking {
        val psiphon = Psiphon(upMs = 100)
        val route = finder(Line(), psiphon).find(
            RouteSearch(all, standby = WarpSettings(protocol = Protocol.Psiphon), standbyAfterMs = 200, standbyGraceMs = 100, viaAuto = true),
        )
        assertEquals(Protocol.Psiphon, route?.settings?.protocol)
        assertTrue(psiphon.running)
    }

    @Test
    fun `WARP overtakes a Psiphon that was up first`() = runBlocking {
        val psiphon = Psiphon(upMs = 50)
        val route = finder(Line(scans = mapOf(Protocol.MasqueH2 to 300L)), psiphon).find(
            RouteSearch(all, standby = WarpSettings(protocol = Protocol.Psiphon), standbyGraceMs = 2_000, viaAuto = true),
        )
        assertEquals(Protocol.MasqueH2, route?.settings?.protocol)
        delay(300)
        assertTrue(psiphon.started)
        assertFalse("the standby is closed", psiphon.running)
    }

    @Test
    fun `nothing that carries ends within the limit with nothing left open`() = runBlocking {
        val line = Line(scans = mapOf(Protocol.MasqueH2 to 20L), up = { _, _ -> null })
        assertNull(finder(line).find(RouteSearch(all, viaAuto = true, limitMs = 500)))
        delay(300)
        assertTrue(line.open.isEmpty())
    }

    @Test
    fun `a disconnect in the middle leaves nothing running`() = runBlocking {
        val line = Line(scans = mapOf(Protocol.MasqueH2 to 20L), up = { _, _ -> null })
        val psiphon = Psiphon(upMs = 5_000)
        val finding = launch(Dispatchers.Default) {
            finder(line, psiphon).find(RouteSearch(all, standby = WarpSettings(protocol = Protocol.Psiphon), viaAuto = true))
        }
        delay(300)
        assertEquals(1, line.open.size)
        finding.cancel()
        finding.join()
        assertTrue(line.open.isEmpty())
        assertFalse(psiphon.running)
    }

    @Test
    fun `a move has to be plainly worth it`() {
        assertFalse(worthMoving(current = 400, found = 600, outside = false))
        assertTrue(worthMoving(current = 100, found = 400, outside = false))
        assertFalse("too slow for video either way", worthMoving(current = 20, found = 200, outside = false))
        assertTrue("WARP only has to match Psiphon", worthMoving(current = 350, found = 360, outside = true))
    }

    @Test
    fun `only public addresses count as IPv6`() {
        fun first(byte: Int) = ByteArray(16).also { it[0] = byte.toByte() }
        assertTrue(NativeIpv6.isPublic(first(0x26)))
        assertFalse("link local", NativeIpv6.isPublic(first(0xfe)))
        assertFalse("unique local", NativeIpv6.isPublic(first(0xfd)))
    }
}
