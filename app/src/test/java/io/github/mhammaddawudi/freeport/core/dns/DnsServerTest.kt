package io.github.mhammaddawudi.freeport.core.dns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

class DnsServerTest {
    private val key = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })

    private fun link(domain: String = "t.example.com", key: String = this.key, name: String = "Mine"): String {
        val json = """{"schema":"x","profile":{"name":"$name","server":{"domain":"$domain","public_key":"$key"}}}"""
        return "soar://" + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
    }

    @Test
    fun `reads a link out of a whole message`() {
        val found = DnsServer.parseAll("save this:\n${link()}\ncottendns://abc\n@channel")
        assertEquals(listOf(DnsServer("t.example.com", key, "Mine")), found)
    }

    @Test
    fun `reads a line and gives it back the same`() {
        val server = DnsServer.parseAll("T.Example.com. $key My own server").single()
        assertEquals("t.example.com $key My own server", server.line)
        assertEquals(listOf(server), DnsServer.parseAll(server.line))
    }

    @Test
    fun `leaves out what cannot work`() {
        assertTrue(DnsServer.parseAll(link(key = "c2hvcnQ=")).isEmpty())
        assertTrue(DnsServer.parseAll(link(domain = "not a domain")).isEmpty())
        assertTrue(DnsServer.parseAll("soar://broken\n# t.example.com $key\nhello there").isEmpty())
    }

    @Test
    fun `a name cannot smuggle in a second line`() {
        assertEquals("ab", DnsServer.parseAll(link(name = "a\\nb")).single().name)
    }

    @Test
    fun `the chosen server is the only one tried, and all are when it is gone`() {
        val own = DnsServer("own.example.com", key, "own")
        val public = DnsServer("public.example.com", key, "public")
        val state = DnsState(public = listOf(public), own = listOf(own))
        assertEquals(listOf(own, public), state.toTry())
        assertEquals(listOf(public), state.copy(selected = public.id).toTry())
        assertEquals(listOf(own, public), state.copy(selected = "removed.example.com").toTry())
    }

    @Test
    fun `every server in the shipped list is valid`() {
        val file = File("../dns/shared/dns-servers.txt")
        val lines = file.readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(lines.size, DnsServer.parseAll(file.readText()).size)
        assertTrue(lines.isNotEmpty())
    }

    @Test
    fun `reads how far a scan is and ignores every other line`() {
        assertEquals(DnsScan(50, 200, 7), DnsScan.parse("scan 50 200 7"))
        assertEquals(0.25f, DnsScan(50, 200, 7).fraction)
        assertEquals(null, DnsScan.parse("scanned 7"))
        assertEquals(null, DnsScan.parse("scan a b c"))
    }
}
