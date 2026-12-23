package org.upscalerelay.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * Runs saves one at a time in the order they were asked for, so the last of
 * several quick changes to a setting is the one that stays stored.
 *
 * A save that fails never reaches whoever asked for it. [onFailure] gets the
 * error instead, with `first` true for the first failure since a save last
 * worked: a full disk fails every progress save, and is worth saying once.
 */
internal class SaveQueue(
    scope: CoroutineScope,
    private val onFailure: (error: Throwable, first: Boolean) -> Unit,
) {
    private val pending = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        scope.launch {
            var failing = false
            for (save in pending) {
                try {
                    save()
                    failing = false
                } catch (error: Throwable) {
                    // Only the queue's own cancellation ends it.
                    currentCoroutineContext().ensureActive()
                    onFailure(error, !failing)
                    failing = true
                }
            }
        }
    }

    fun save(block: suspend () -> Unit) {
        pending.trySend(block)
    }

    /** Runs [block] behind every save already asked for; its result, or its error, is the caller's. */
    suspend fun <T> inOrder(block: suspend () -> T): T {
        val result = CompletableDeferred<T>()
        pending.send { result.completeWith(runCatching { block() }) }
        return result.await()
    }

    /** Takes no more saves. Those already asked for still run. */
    fun close() {
        pending.close()
    }
}
