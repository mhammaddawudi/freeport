package io.github.mhammaddawudi.freeport.core

import org.junit.Assert.assertEquals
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
                        input.readFully(ByteArray(head[4].toInt() + 2))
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
    fun aTunnelThatAnswersEveryConnectionOpensAll() {
        assertEquals(SocksProbe.OPENS_TRIED, SocksProbe.opens(proxy { true }, timeoutMs = 1_000))
    }

    @Test
    fun aTunnelThatDropsMostNewConnectionsFailsEarly() {
        val opened = SocksProbe.opens(proxy { it == 0 }, timeoutMs = 500)
        assertEquals(1, opened)
        assert(opened < SocksProbe.OPENS_NEEDED)
    }
}
