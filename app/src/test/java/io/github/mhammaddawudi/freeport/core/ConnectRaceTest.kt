package io.github.mhammaddawudi.freeport.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

class ConnectRaceTest {

    /** Up after [upMs], or never carrying when null. */
    private data class Try(val name: String, val lane: String, val upMs: Long?, val patienceMs: Long = 10_000)

    private class Rig {
        val open = AtomicInteger()
        val mostInLane = AtomicInteger()
        val discarded = ConcurrentLinkedQueue<String>()
        val failed = ConcurrentLinkedQueue<String>()
        val race = ConnectRace<Try, String>(
            scope = CoroutineScope(Dispatchers.Default),
            lane = { it.lane },
            patience = { it.patienceMs },
            open = { candidate ->
                mostInLane.accumulateAndGet(open.incrementAndGet(), ::maxOf)
                try {
                    delay(candidate.upMs ?: 60_000)
                    candidate.name
                } finally {
                    open.decrementAndGet()
                }
            },
            discard = { discarded += it },
            onFailed = { failed += it.name },
        )

        fun run(vararg tries: Try): String? = runBlocking {
            val candidates = Channel<Try>(Channel.UNLIMITED)
            tries.forEach { candidates.trySend(it) }
            candidates.close()
            withTimeout(5_000) { race.run(candidates, 4_000) }
        }
    }

    @Test
    fun `a dead protocol does not hold back one that carries`() {
        val rig = Rig()
        assertEquals("h2", rig.run(Try("wg", "wireguard", null), Try("h2", "masque", 200)))
        runBlocking { withTimeout(2_000) { rig.race.running?.join() } }
        assertEquals("the loser is closed after the race", 0, rig.open.get())
    }

    @Test
    fun `one lane never opens two tunnels at once`() {
        val rig = Rig()
        assertEquals("second", rig.run(Try("first", "masque", null, patienceMs = 200), Try("second", "masque", 100)))
        assertEquals(1, rig.mostInLane.get())
        assertEquals(listOf("first"), rig.failed.toList())
    }

    @Test
    fun `with nothing else waiting a slow one is given its time`() {
        assertEquals("slow", Rig().run(Try("slow", "masque", 700, patienceMs = 100)))
    }

    @Test
    fun `nothing that carries ends the race with nothing`() {
        val race = ConnectRace<String, String>(CoroutineScope(Dispatchers.Default), { it }, { 100 }, { null }, {})
        runBlocking {
            val candidates = Channel<String>(Channel.UNLIMITED)
            candidates.trySend("a")
            candidates.trySend("b")
            candidates.close()
            assertNull(withTimeout(3_000) { race.run(candidates, 4_000) })
        }
    }

    @Test
    fun `cancelling the race closes what it was opening`() {
        val rig = Rig()
        runBlocking {
            val candidates = Channel<Try>(Channel.UNLIMITED)
            candidates.trySend(Try("wg", "wireguard", null))
            val racing = launch { rig.race.run(candidates, 4_000) }
            delay(300)
            assertEquals(1, rig.open.get())
            racing.cancel()
            racing.join()
            assertEquals(0, rig.open.get())
        }
    }

    @Test
    fun `a candidate found later can still win`() {
        val rig = Rig()
        runBlocking {
            val candidates = Channel<Try>(Channel.UNLIMITED)
            candidates.trySend(Try("wg", "wireguard", null))
            launch {
                delay(200)
                candidates.send(Try("h2", "masque", 50))
            }
            assertEquals("h2", withTimeout(3_000) { rig.race.run(candidates, 4_000) })
            assertTrue(rig.discarded.isEmpty())
        }
    }

    @Test
    fun `the race ends at its limit even while something is still trying`() {
        val rig = Rig()
        runBlocking {
            val candidates = Channel<Try>(Channel.UNLIMITED)
            candidates.trySend(Try("wg", "wireguard", null))
            assertNull(withTimeout(2_000) { rig.race.run(candidates, 300) })
            withTimeout(2_000) { rig.race.running?.join() }
            assertEquals(0, rig.open.get())
        }
    }
}
