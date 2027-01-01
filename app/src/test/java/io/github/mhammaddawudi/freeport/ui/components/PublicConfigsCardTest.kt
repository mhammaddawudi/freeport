package io.github.mhammaddawudi.freeport.ui.components

import io.github.mhammaddawudi.freeport.core.ConnectionState
import io.github.mhammaddawudi.freeport.data.Protocol
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicConfigsCardTest {
    @Test
    fun `a search is given its time before another way is offered`() {
        val connecting = ConnectionState.Connecting(Protocol.MasqueH2, null, false)
        assertFalse(needsAnotherWay(connecting, waitedLong = false))
        assertTrue(needsAnotherWay(connecting, waitedLong = true))
    }

    @Test
    fun `nothing is urgent before connecting`() {
        assertFalse(needsAnotherWay(ConnectionState.Idle, waitedLong = true))
    }
}
