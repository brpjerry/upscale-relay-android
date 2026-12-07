package org.upscalerelay.player.mpv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/** One seekable timestamp interval reported in mpv's `demuxer-cache-state`. */
data class CacheSeekableRange(val startSeconds: Double, val endSeconds: Double)

/**
 * Snapshot of mpv's `demuxer-cache-state` node.
 *
 * Keeps both the seekability metadata (`seekable-ranges`, `cache-end`, `eof`,
 * `eof-cached`) used to decide whether a forward seek stays in mpv's cache and
 * the byte/duration pair (`fw-bytes`, `cache-duration`) used to size the
 * server's buffer target from a single notification.
 */
data class DemuxerCacheState(
    val seekableRanges: List<CacheSeekableRange> = emptyList(),
    val cacheEndSeconds: Double? = null,
    val eof: Boolean = false,
    val eofCached: Boolean = false,
    val forwardBytes: Long? = null,
    val cacheDurationMillis: Long? = null,
)

/**
 * Parses mpv's `demuxer-cache-state` JSON node; null when [json] is not a
 * JSON object. Malformed individual fields are ignored rather than discarding
 * the rest of the notification.
 */
internal fun parseDemuxerCacheState(json: String): DemuxerCacheState? {
    val obj = runCatching { Json.parseToJsonElement(json) as? JsonObject }.getOrNull() ?: return null
    val ranges = (obj["seekable-ranges"] as? JsonArray).orEmpty().mapNotNull { entry ->
        val rangeObj = entry as? JsonObject ?: return@mapNotNull null
        val start = rangeObj["start"].finiteDouble() ?: return@mapNotNull null
        val end = rangeObj["end"].finiteDouble() ?: return@mapNotNull null
        if (end < start) return@mapNotNull null
        CacheSeekableRange(start, end)
    }
    val cacheEnd = obj["cache-end"].finiteDouble()
    val eof = obj["eof"].jsonBoolean()
    val eofCached = obj["eof-cached"].jsonBoolean()
    val forwardBytes = obj["fw-bytes"].nonNegativeLong()
    val cacheDurationMillis = obj["cache-duration"].finiteDouble()
        ?.takeIf { it >= 0.0 }
        ?.let { (it * 1000.0).toLong() }
    return DemuxerCacheState(
        seekableRanges = ranges,
        cacheEndSeconds = cacheEnd,
        eof = eof,
        eofCached = eofCached,
        forwardBytes = forwardBytes,
        cacheDurationMillis = cacheDurationMillis,
    )
}

/**
 * Whether [targetSeconds] lies strictly forward of [currentSeconds] inside a
 * seekable range of mpv's demuxer cache ([cacheState]).
 *
 * With `demuxer-max-back-bytes=0`, mpv drops packets behind the reader, so
 * `seekable-ranges` starts at the next cached keyframe ahead of playback and
 * ends at the last seekable timestamp in cache (which can trail `cache-end` on
 * an incomplete live stream or slightly exceed it when audio extends past the
 * last video frame).
 */
fun cachedForwardSeekPossible(
    targetSeconds: Double,
    currentSeconds: Double?,
    cacheState: DemuxerCacheState?,
): Boolean {
    if (!targetSeconds.isFinite() || currentSeconds == null || !currentSeconds.isFinite()) return false
    if (targetSeconds <= currentSeconds) return false
    if (cacheState == null || cacheState.seekableRanges.isEmpty()) return false
    val cacheEnd = cacheState.cacheEndSeconds?.takeIf { it.isFinite() }
    val atEof = cacheState.eof || cacheState.eofCached
    for (range in cacheState.seekableRanges) {
        if (!range.startSeconds.isFinite() || !range.endSeconds.isFinite()) continue
        if (range.endSeconds < range.startSeconds) continue
        val hi = if (cacheEnd != null) minOf(range.endSeconds, cacheEnd) else range.endSeconds
        if (targetSeconds < range.startSeconds) continue
        if (if (atEof) targetSeconds <= hi else targetSeconds < hi) return true
    }
    return false
}

/** Read-only stream state inspected by [CachedSeekCoordinator] under its lock. */
internal data class CachedSeekSnapshot(
    val eligible: Boolean,
    val generation: Long,
    val observedTimePos: Double?,
    val cacheState: DemuxerCacheState?,
)

/**
 * Coordinates cached forward seeks within an active relay epoch:
 *
 * - Confirms mpv accepted the seek via `MPV_EVENT_SEEK` (~1-5 ms) with a
 *   bounded timeout ([confirmTimeoutMillis]), returning `false` so callers
 *   fall back cleanly to a relay-protocol seek.
 * - Maintains a seek floor across back-to-back seeks while `time-pos` still
 *   reports the pre-seek timestamp, so an immediate backward seek behind a
 *   just-accepted forward target rejects the cache right away.
 * - Clears the floor once mpv finishes landing (`PLAYBACK_RESTART` after
 *   `time-pos` updates, `time-pos` reaching `floor - 1s` while not seeking,
 *   or [floorTimeoutNanos] elapsing) and signals completion so callers can
 *   refresh UI position and buffer reports immediately.
 */
internal class CachedSeekCoordinator(
    private val lock: Any = Any(),
    private val confirmTimeoutMillis: Long = DEFAULT_CONFIRM_TIMEOUT_MILLIS,
    private val floorTimeoutNanos: Long = DEFAULT_FLOOR_TIMEOUT_NANOS,
    private val clockNanos: () -> Long = System::nanoTime,
) {
    private var waiter: CompletableDeferred<Boolean>? = null
    private var waiterGeneration: Long = -1L
    private var pendingTarget: Double? = null
    private var dispatched: Boolean = false
    private var dispatchedAtNanos: Long = 0L
    private var floor: Double? = null
    private var floorSetAtNanos: Long = 0L
    private var timePosUpdatedSinceFloor: Boolean = false
    private var restartSeenSinceFloor: Boolean = false

    fun cancelLocked() {
        val pending = waiter
        waiter = null
        waiterGeneration = -1L
        pendingTarget = null
        dispatched = false
        dispatchedAtNanos = 0L
        floor = null
        floorSetAtNanos = 0L
        timePosUpdatedSinceFloor = false
        restartSeenSinceFloor = false
        pending?.complete(false)
    }

    fun isWaiterActiveLocked(candidate: CompletableDeferred<Boolean>): Boolean =
        waiter === candidate && !candidate.isCompleted

    fun canSeekLocked(
        targetSeconds: Double,
        streamEligible: Boolean,
        observedTimePos: Double?,
        cacheState: DemuxerCacheState?,
    ): Boolean {
        if (!streamEligible) return false
        expireStaleDispatchedLocked()
        return cachedForwardSeekPossible(
            targetSeconds = targetSeconds,
            currentSeconds = effectiveCurrentLocked(observedTimePos),
            cacheState = cacheState,
        )
    }

    fun onSeekEventLocked(generation: Long) {
        val pending = waiter ?: return
        if (pending.isCompleted || generation != waiterGeneration) return
        val target = pendingTarget
        waiter = null
        waiterGeneration = -1L
        pendingTarget = null
        dispatched = false
        dispatchedAtNanos = 0L
        if (target != null) {
            floor = floor?.let { maxOf(it, target) } ?: target
            floorSetAtNanos = clockNanos()
            timePosUpdatedSinceFloor = false
            restartSeenSinceFloor = false
        }
        pending.complete(true)
    }

    /**
     * Called when mpv updates `time-pos` or `seeking`. Returns `true` when
     * the cached seek floor just cleared (meaning the seek landed and the
     * caller should publish the new position and buffer state right away).
     */
    fun onMetricsUpdatedLocked(
        seeking: Boolean,
        observedTimePos: Double?,
        timePosChanged: Boolean = false,
    ): Boolean {
        expireStaleDispatchedLocked()
        if (timePosChanged && floor != null && waiter == null) {
            timePosUpdatedSinceFloor = true
        }
        val currentFloor = floor ?: return false
        if (seeking || waiter != null) return false
        val reached = observedTimePos != null && observedTimePos.isFinite() &&
            observedTimePos >= currentFloor - FLOOR_TOLERANCE_SECONDS
        val restarted = restartSeenSinceFloor && timePosUpdatedSinceFloor
        val timedOut = clockNanos() - floorSetAtNanos >= floorTimeoutNanos
        if (reached || restarted || timedOut) {
            floor = null
            floorSetAtNanos = 0L
            timePosUpdatedSinceFloor = false
            restartSeenSinceFloor = false
            return true
        }
        return false
    }

    /**
     * Called on a post-attach `PLAYBACK_RESTART`. Clears the floor and returns
     * `true` when the seek has finished decoding and `time-pos` reflects the
     * landed position (rather than a stale pre-seek reading).
     */
    fun onPlaybackRestartLocked(seeking: Boolean, observedTimePos: Double?): Boolean {
        expireStaleDispatchedLocked()
        val currentFloor = floor ?: return false
        if (waiter != null) return false
        restartSeenSinceFloor = true
        if (seeking) return false
        val reached = observedTimePos != null && observedTimePos.isFinite() &&
            observedTimePos >= currentFloor - FLOOR_TOLERANCE_SECONDS
        if (timePosUpdatedSinceFloor || reached) {
            floor = null
            floorSetAtNanos = 0L
            timePosUpdatedSinceFloor = false
            restartSeenSinceFloor = false
            return true
        }
        return false
    }

    fun isPendingLocked(seeking: Boolean, observedTimePos: Double?): Boolean {
        onMetricsUpdatedLocked(seeking, observedTimePos)
        return waiter != null || floor != null
    }

    internal fun currentFloorLocked(): Double? = floor

    suspend fun seek(
        targetSeconds: Double,
        snapshotLocked: () -> CachedSeekSnapshot,
        submitCommandLocked: (
            generation: Long,
            waiter: CompletableDeferred<Boolean>,
            onDispatchedLocked: () -> Unit,
        ) -> Boolean,
    ): Boolean {
        val initialGeneration = synchronized(lock) {
            val snap = snapshotLocked()
            if (!canSeekLocked(targetSeconds, snap.eligible, snap.observedTimePos, snap.cacheState)) {
                return false
            }
            snap.generation
        }

        // Wait for any already-dispatched cached seek to confirm or time out so
        // its MPV_EVENT_SEEK cannot falsely confirm this seek.
        while (true) {
            val existing = synchronized(lock) {
                expireStaleDispatchedLocked()
                waiter?.takeIf { !it.isCompleted }
            } ?: break
            val settled = withTimeoutOrNull(confirmTimeoutMillis) { existing.await() }
            if (settled == null) {
                synchronized(lock) {
                    if (waiter === existing) {
                        waiter = null
                        waiterGeneration = -1L
                        pendingTarget = null
                        dispatched = false
                        dispatchedAtNanos = 0L
                    }
                }
                existing.complete(false)
                break
            }
        }

        val currentWaiter = CompletableDeferred<Boolean>()
        val submitted = synchronized(lock) {
            val snap = snapshotLocked()
            if (snap.generation != initialGeneration ||
                !canSeekLocked(targetSeconds, snap.eligible, snap.observedTimePos, snap.cacheState)
            ) {
                false
            } else {
                waiter = currentWaiter
                waiterGeneration = initialGeneration
                pendingTarget = targetSeconds
                dispatched = false
                dispatchedAtNanos = 0L
                val ok = submitCommandLocked(initialGeneration, currentWaiter) {
                    if (waiter === currentWaiter) {
                        dispatched = true
                        dispatchedAtNanos = clockNanos()
                    }
                }
                if (!ok && waiter === currentWaiter) {
                    waiter = null
                    waiterGeneration = -1L
                    pendingTarget = null
                    dispatched = false
                    dispatchedAtNanos = 0L
                }
                ok
            }
        }
        if (!submitted) {
            currentWaiter.complete(false)
            return false
        }

        var cancelled = false
        val accepted = try {
            withTimeoutOrNull(confirmTimeoutMillis) { currentWaiter.await() } == true
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        } finally {
            synchronized(lock) {
                // If cancelled before the command reached mpv, disarm the waiter
                // so the queued command skips sending the seek. Once dispatched,
                // leave it armed (bounded by confirmTimeoutMillis) so mpv's
                // MPV_EVENT_SEEK records the real floor instead of confusing a
                // follow-up seek.
                if (waiter === currentWaiter && (!cancelled || !dispatched)) {
                    waiter = null
                    waiterGeneration = -1L
                    pendingTarget = null
                    dispatched = false
                    dispatchedAtNanos = 0L
                    currentWaiter.complete(false)
                }
            }
        }

        return synchronized(lock) {
            val after = snapshotLocked()
            accepted && after.generation == initialGeneration && after.eligible
        }
    }

    private fun effectiveCurrentLocked(observedTimePos: Double?): Double? {
        var current = observedTimePos?.takeIf { it.isFinite() }
        floor?.let { f ->
            current = if (current != null) maxOf(current!!, f) else f
        }
        if (dispatched) {
            pendingTarget?.let { p ->
                current = if (current != null) maxOf(current!!, p) else p
            }
        }
        return current
    }

    private fun expireStaleDispatchedLocked() {
        val pending = waiter ?: return
        if (dispatched && !pending.isCompleted &&
            clockNanos() - dispatchedAtNanos >= confirmTimeoutMillis * NANOS_PER_MILLI
        ) {
            waiter = null
            waiterGeneration = -1L
            pendingTarget = null
            dispatched = false
            dispatchedAtNanos = 0L
            pending.complete(false)
        }
    }

    companion object {
        /** How long to wait for mpv's `MPV_EVENT_SEEK` (~1-5 ms when accepted) before falling back. */
        const val DEFAULT_CONFIRM_TIMEOUT_MILLIS = 250L
        private const val DEFAULT_FLOOR_TIMEOUT_NANOS = 2_000_000_000L
        private const val FLOOR_TOLERANCE_SECONDS = 1.0
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}

private fun JsonElement?.finiteDouble(): Double? =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it.isFinite() }

private fun JsonElement?.nonNegativeLong(): Long? =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0L }

private fun JsonElement?.jsonBoolean(): Boolean =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true
