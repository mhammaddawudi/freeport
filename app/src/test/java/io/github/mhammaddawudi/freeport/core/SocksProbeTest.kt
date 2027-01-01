package io.github.mhammaddawudi.freeport.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class SocksProbeTest {

    /**
     * A SOCKS5 proxy that grants every CONNECT and answers HTTP only on the
     * connections [answers] lets through, the rest left hanging, the way a
     * tunnel filtered in bursts behaves.
     */
    private fun proxy(answers: (Int) -> Boolean): Int {
        val server = ServerSocket(0)
        val count = AtomicInteger()
        thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                val index = count.getAndIncrement()
                thread(isDaemon = true) {
                    runCatching {
                        val input = DataInputStream(socket.getInputStream())
                        val output = socket.getOutputStream()
                        input.readFully(ByteArray(3))
                        output.write(byteArrayOf(5, 0))
                        val head = ByteArray(5).also { input.readFully(it) }
                        // An address is four bytes, the first already read; a name says its length.
                        input.readFully(ByteArray(if (head[3].toInt() == 1) 5 else head[4].toInt() + 2))
                        output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                        if (answers(index)) output.write("HTTP/1.1 204 No Content\r\n\r\n".toByteArray())
                        Thread.sleep(10_000)
                    }
                    runCatching { socket.close() }
                }
            }
        }
        return server.localPort
    }

    @Test
    fun aTunnelThatAnswersIsFoundHealthyAtOnce() = runBlocking {
        val port = proxy { true }
        val started = System.nanoTime()
        assertTrue(SocksProbe.healthy(port, SocksProbe.OPENS_NEEDED))
        assertTrue(SocksProbe.healthy(port))
        assertTrue("no waiting for the slowest", (System.nanoTime() - started) / 1_000_000 < 2_000)
    }

    @Test
    fun aTunnelThatDropsMostNewConnectionsIsNotHealthy() = runBlocking {
        val port = proxy { it == 0 }
        val started = System.nanoTime()
        assertFalse(SocksProbe.healthy(port, SocksProbe.OPENS_NEEDED, withinMs = 600))
        assertTrue("given up on time", (System.nanoTime() - started) / 1_000_000 < 1_500)
    }
}
