package io.github.mhammaddawudi.freeport.core

import io.github.mhammaddawudi.freeport.data.Protocol
import io.github.mhammaddawudi.freeport.data.WarpSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeExitTest {

    private fun unlocked(protocol: Protocol, country: String) =
        WarpSettings(protocol = protocol, regionUnlock = true, exitCountry = country)

    @Test
    fun `masque over h3 makes its handshake from germany`() {
        val settings = unlocked(Protocol.MasqueH3, "DE")
        assertEquals("DE", NativeExit.handoff(settings))
        assertEquals("DE", CorePayloads.environment(settings)["WARP_HANDSHAKE_VIA"])
        assertTrue(NativeExit.covers(settings))
    }

    @Test
    fun `the handoff needs quic, region unlock and a country it reaches`() {
        assertNull(NativeExit.handoff(unlocked(Protocol.MasqueH2, "DE")))
        assertNull(NativeExit.handoff(unlocked(Protocol.MasqueH3, "FR")))
        assertNull(NativeExit.handoff(unlocked(Protocol.MasqueH3, "DE").copy(regionUnlock = false)))
        assertEquals("", CorePayloads.environment(unlocked(Protocol.MasqueH3, "FR"))["WARP_HANDSHAKE_VIA"])
    }

    @Test
    fun `warp in warp exits through a nat64 in the chosen country`() {
        val arguments = CorePayloads.coreArguments(unlocked(Protocol.Gool, "GB"), "/x")
        assertEquals(listOf("--gool", "--nat64", "GB"), arguments.take(3))
        assertFalse("--gool-classic" in arguments)
    }

    @Test
    fun `warp in warp stays classic without a nat64 country`() {
        val arguments = CorePayloads.coreArguments(unlocked(Protocol.Gool, "DE"), "/x")
        assertEquals("--gool-classic", arguments.first())
        assertFalse(NativeExit.covers(unlocked(Protocol.Gool, "DE")))
    }

    @Test
    fun `once it failed the relay carries the exit`() {
        val settings = unlocked(Protocol.Gool, "NL").copy(nativeExit = false)
        assertNull(NativeExit.nat64(settings))
        assertEquals("--gool-classic", CorePayloads.coreArguments(settings, "/x").first())
    }
}
