package io.github.mhammaddawudi.freeport.core.configs

import org.junit.Assert.assertEquals
import org.junit.Test

class PublicNamesTest {

    @Test
    fun `keeps the flag the label carries`() {
        assertEquals("🇩🇪", PublicNames.flagOf("@channel 🇩🇪 Berlin ads"))
    }

    @Test
    fun `builds a flag from a country the label names`() {
        assertEquals("🇳🇱", PublicNames.flagOf("join-us | Netherlands-02"))
        assertEquals("🇫🇮", PublicNames.flagOf("srv fi 7"))
    }

    @Test
    fun `no flag when the label names no country`() {
        assertEquals("", PublicNames.flagOf("best free vpn"))
    }

    @Test
    fun `names by position and drops the label`() {
        val link = ShareLink.parse("trojan://secret@1.2.3.4:443?security=tls#%F0%9F%87%A9%F0%9F%87%AA%20some%20channel")!!
        assertEquals("Freeport 3 🇩🇪", PublicNames.of(2, link))
    }
}
