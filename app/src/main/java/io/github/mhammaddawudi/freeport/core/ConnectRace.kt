package io.github.mhammaddawudi.freeport.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Opens several tunnels side by side and keeps the first that carries.
 *
 * On a filtered line nobody can say beforehand which protocol gets through,
 * and trying them one after another made the person wait out every dead one.
 * Candidates arrive on a channel as they are found and go to their lane:
 * lanes run beside each other, and within a lane one candidate runs at a
 * time, since two tunnels on one identity would push each other out.
 *
 * A candidate that has had its [patience] makes way when another waits in
 * its lane; with nothing waiting it keeps trying until [open] gives up.
 */
internal class ConnectRace<C, T : Any>(
    /** Where the tunnels are opened, and where the losers are closed after [run] has returned. */
    private val scope: CoroutineScope,
    private val lane: (C) -> String,
    private val patience: (C) -> Long,
    /** Opens one candidate, or null when it does not carry. Must close what it started when cancelled. */
    private val open: suspend (C) -> T?,
    /** Closes a tunnel that came up after another had already won. */
    private val discard: suspend (T) -> Unit,
    private val onWon: (T) -> Unit = {},
    private val onFailed: (C) -> Unit = {},
) {
    /** The opening, and after the race the closing of the losers. */
    @Volatile
    var running: Job? = null
        private set

    /**
     * The first tunnel up, or null once [candidates] is closed and every one
     * of them failed, or after [limitMs]. The losers are closed behind the
     * winner's back: closing one can take seconds nobody should wait for.
     */
    suspend fun run(candidates: ReceiveChannel<C>, limitMs: Long): T? {
        val winner = CompletableDeferred<T?>()
        val racing = scope.launch {
            val lanes = HashMap<String, Channel<C>>()
            val workers = mutableListOf<Job>()
            launch {
                delay(limitMs)
                winner.complete(null)
            }.also { limit ->
                for (candidate in candidates) {
                    val queue = lanes.getOrPut(lane(candidate)) {
                        Channel<C>(Channel.UNLIMITED).also { fresh -> workers += launch { work(fresh, winner) } }
                    }
                    queue.send(candidate)
                }
                lanes.values.forEach { it.close() }
                workers.joinAll()
                limit.cancel()
            }
        }
        running = racing
        // Whatever ended the opening, the caller must not wait for ever.
        racing.invokeOnCompletion { winner.complete(null) }
        try {
            return winner.await().also { racing.cancel() }
        } catch (e: Throwable) {
            withContext(NonCancellable) { racing.cancelAndJoin() }
            throw e
        }
    }

    private suspend fun work(queue: Channel<C>, winner: CompletableDeferred<T?>) = coroutineScope {
        var next: C? = null
        while (true) {
            val candidate = next ?: queue.receiveCatching().getOrNull() ?: break
            next = null
            val attempt = attempt(candidate, winner)
            var waited = 0L
            while (attempt.isActive) {
                delay(TICK_MS)
                waited += TICK_MS
                if (waited < patience(candidate)) continue
                next = queue.tryReceive().getOrNull() ?: continue
                attempt.cancelAndJoin()
            }
            if (!winner.isCompleted) onFailed(candidate)
        }
    }

    /**
     * Hands the tunnel over in the same step that finds it up: a tunnel
     * returned to a caller that was cancelled meanwhile would be left running.
     */
    private fun CoroutineScope.attempt(candidate: C, winner: CompletableDeferred<T?>): Job = launch {
        val up = open(candidate) ?: return@launch
        if (winner.complete(up)) onWon(up) else withContext(NonCancellable) { discard(up) }
    }

    private companion object {
        const val TICK_MS = 100L
    }
}
