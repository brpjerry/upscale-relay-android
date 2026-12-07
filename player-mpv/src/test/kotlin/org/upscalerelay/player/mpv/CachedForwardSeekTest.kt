package org.upscalerelay.player.mpv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CachedForwardSeekTest {
    // Bugs caught: 0, False positives: 0
    @Test
    fun `parseDemuxerCacheState reads seekable ranges, eof flags, and buffer metrics`() {
        val full = """
            {
                "seekable-ranges": [
                    {"start": 10.0, "end": 40.5},
                    {"start": "bad", "end": 50.0},
                    {"start": 60.0, "end": 55.0},
                    {"start": 70.0, "end": 85.25}
                ],
                "bof-cached": false,
                "eof": false,
                "eof-cached": true,
                "fw-bytes": 104857600,
                "cache-end": 85.0,
                "cache-duration": 20.5
            }
        """.trimIndent()
        val parsed = parseDemuxerCacheState(full)
        assertNotNull(parsed)
        assertEquals(
            listOf(CacheSeekableRange(10.0, 40.5), CacheSeekableRange(70.0, 85.25)),
            parsed!!.seekableRanges,
        )
        assertEquals(85.0, parsed.cacheEndSeconds!!, 0.0)
        assertFalse(parsed.eof)
        assertTrue(parsed.eofCached)
        assertEquals(104_857_600L, parsed.forwardBytes)
        assertEquals(20_500L, parsed.cacheDurationMillis)

        // Seekability survives notifications that omit cache-duration (e.g. at EOF).
        val eofOnly = parseDemuxerCacheState(
            """{"seekable-ranges":[{"start":5.0,"end":30.0}],"cache-end":30.0,"eof":true,"fw-bytes":0}""",
        )
        assertNotNull(eofOnly)
        assertEquals(listOf(CacheSeekableRange(5.0, 30.0)), eofOnly!!.seekableRanges)
        assertTrue(eofOnly.eof)
        assertNull(eofOnly.cacheDurationMillis)

        // Malformed JSON and non-object roots return null.
        assertNull(parseDemuxerCacheState("not json"))
        assertNull(parseDemuxerCacheState("[]"))
        assertNull(parseDemuxerCacheState("123"))
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `cachedForwardSeekPossible checks direction, ranges, cache-end clamping, and eof`() {
        val live = DemuxerCacheState(
            seekableRanges = listOf(CacheSeekableRange(10.0, 40.0)),
            cacheEndSeconds = 48.0,
            eof = false,
            eofCached = false,
        )
        // Strictly forward and inside [start, min(end, cacheEnd)).
        assertTrue(cachedForwardSeekPossible(10.0, 2.0, live))
        assertTrue(cachedForwardSeekPossible(25.0, 2.0, live))
        assertTrue(cachedForwardSeekPossible(39.9, 2.0, live))
        // Backward or equal position never uses forward-only cache seek.
        assertFalse(cachedForwardSeekPossible(10.0, 10.0, live))
        assertFalse(cachedForwardSeekPossible(12.0, 15.0, live))
        // Evicted GOP gap before the first cached keyframe.
        assertFalse(cachedForwardSeekPossible(7.0, 2.0, live))
        // At or past seekable end (even when cacheEnd extends further) on a live stream.
        assertFalse(cachedForwardSeekPossible(40.0, 2.0, live))
        assertFalse(cachedForwardSeekPossible(44.0, 2.0, live))

        // At EOF, audio can push range.end slightly past video cache-end: clamp to cache-end.
        val atEof = DemuxerCacheState(
            seekableRanges = listOf(CacheSeekableRange(10.0, 89.98)),
            cacheEndSeconds = 89.95,
            eof = true,
            eofCached = true,
        )
        assertTrue(cachedForwardSeekPossible(89.95, 2.0, atEof))
        assertFalse(cachedForwardSeekPossible(89.97, 2.0, atEof))

        // eofCached alone also allows seeking right up to the clamped tail.
        val eofCachedOnly = atEof.copy(eof = false, eofCached = true)
        assertTrue(cachedForwardSeekPossible(89.95, 2.0, eofCachedOnly))

        // Multiple ranges: inside second range works, gap between ranges falls back.
        val multi = DemuxerCacheState(
            seekableRanges = listOf(
                CacheSeekableRange(5.0, 12.0),
                CacheSeekableRange(20.0, 30.0),
            ),
            cacheEndSeconds = 30.0,
            eof = false,
        )
        assertTrue(cachedForwardSeekPossible(25.0, 15.0, multi))
        assertFalse(cachedForwardSeekPossible(16.0, 15.0, multi))

        // Missing state, empty ranges, null/non-finite numbers all return false.
        assertFalse(cachedForwardSeekPossible(15.0, 2.0, null))
        assertFalse(cachedForwardSeekPossible(15.0, 2.0, DemuxerCacheState()))
        assertFalse(cachedForwardSeekPossible(15.0, null, live))
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertFalse(cachedForwardSeekPossible(bad, 2.0, live))
            assertFalse(cachedForwardSeekPossible(15.0, bad, live))
        }
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `coordinator confirms seek event, guards back-to-back seeks with floor, and lands cleanly`() = runBlocking {
        val lock = Any()
        var nowNanos = 1_000_000_000L
        val coordinator = CachedSeekCoordinator(
            lock = lock,
            confirmTimeoutMillis = 100L,
            floorTimeoutNanos = 2_000_000_000L,
            clockNanos = { nowNanos },
        )
        val cache = DemuxerCacheState(
            seekableRanges = listOf(CacheSeekableRange(10.0, 50.0)),
            cacheEndSeconds = 50.0,
            eof = false,
        )
        var eligible = true
        var generation = 1L
        var timePos: Double? = 2.0
        val sent = mutableListOf<Double>()

        fun snapshot() = CachedSeekSnapshot(eligible, generation, timePos, cache)

        // 1) Accepted forward seek confirms via MPV_EVENT_SEEK and sets floor.
        val first = coordinator.seek(
            targetSeconds = 20.0,
            snapshotLocked = ::snapshot,
            submitCommandLocked = { gen, _, onDispatched ->
                onDispatched()
                sent += 20.0
                launch {
                    synchronized(lock) { coordinator.onSeekEventLocked(gen) }
                }
                true
            },
        )
        assertTrue(first)
        assertEquals(listOf(20.0), sent)
        synchronized(lock) {
            assertEquals(20.0, coordinator.currentFloorLocked()!!, 0.0)
            assertTrue(coordinator.isPendingLocked(seeking = false, observedTimePos = timePos))
        }

        // 2) While time-pos is still stale (2.0), seeking back behind the floor (15.0) is rejected without sending.
        val behindFloor = coordinator.seek(
            targetSeconds = 15.0,
            snapshotLocked = ::snapshot,
            submitCommandLocked = { _, _, _ ->
                sent += 15.0
                true
            },
        )
        assertFalse(behindFloor)
        assertEquals(listOf(20.0), sent)

        // 3) Seeking further forward (30.0) ahead of the floor succeeds and raises the floor.
        val ahead = coordinator.seek(
            targetSeconds = 30.0,
            snapshotLocked = ::snapshot,
            submitCommandLocked = { gen, _, onDispatched ->
                onDispatched()
                sent += 30.0
                launch {
                    synchronized(lock) { coordinator.onSeekEventLocked(gen) }
                }
                true
            },
        )
        assertTrue(ahead)
        assertEquals(listOf(20.0, 30.0), sent)
        synchronized(lock) { assertEquals(30.0, coordinator.currentFloorLocked()!!, 0.0) }

        // 4) A premature PLAYBACK_RESTART while time-pos is still stale (2.0) does not clear the floor.
        synchronized(lock) {
            assertFalse(coordinator.onPlaybackRestartLocked(seeking = false, observedTimePos = timePos))
            assertEquals(30.0, coordinator.currentFloorLocked()!!, 0.0)
        }

        // 5) Once time-pos updates to the landed position and seeking is false, the floor clears and notifies.
        timePos = 30.0
        synchronized(lock) {
            assertTrue(coordinator.onMetricsUpdatedLocked(seeking = false, observedTimePos = timePos, timePosChanged = true))
            assertNull(coordinator.currentFloorLocked())
            assertFalse(coordinator.isPendingLocked(seeking = false, observedTimePos = timePos))
        }

        // 6) Ineligible stream (e.g. before epoch release or !attachedCoversView) rejects immediately.
        eligible = false
        val ineligible = coordinator.seek(
            targetSeconds = 40.0,
            snapshotLocked = ::snapshot,
            submitCommandLocked = { _, _, _ ->
                sent += 40.0
                true
            },
        )
        assertFalse(ineligible)
        assertEquals(listOf(20.0, 30.0), sent)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `coordinator times out cleanly when mpv ignores seek and cancels cleanly on stream retirement`() = runBlocking {
        val lock = Any()
        var nowNanos = 1_000_000_000L
        val coordinator = CachedSeekCoordinator(
            lock = lock,
            confirmTimeoutMillis = 50L,
            floorTimeoutNanos = 2_000_000_000L,
            clockNanos = { nowNanos },
        )
        val cache = DemuxerCacheState(
            seekableRanges = listOf(CacheSeekableRange(10.0, 50.0)),
            cacheEndSeconds = 50.0,
        )
        var generation = 1L
        fun snapshot() = CachedSeekSnapshot(true, generation, 2.0, cache)

        // 1) Timeout when MPV_EVENT_SEEK never arrives.
        val timedOut = coordinator.seek(
            targetSeconds = 20.0,
            snapshotLocked = ::snapshot,
            submitCommandLocked = { _, _, onDispatched ->
                onDispatched()
                true
            },
        )
        assertFalse(timedOut)
        synchronized(lock) {
            assertNull(coordinator.currentFloorLocked())
            assertFalse(coordinator.isPendingLocked(seeking = false, observedTimePos = 2.0))
        }

        // 2) Stream retirement (prepareReload / END_FILE) cancels in-flight confirmation immediately.
        val retiring = async {
            coordinator.seek(
                targetSeconds = 25.0,
                snapshotLocked = ::snapshot,
                submitCommandLocked = { _, _, onDispatched ->
                    onDispatched()
                    true
                },
            )
        }
        delay(10)
        synchronized(lock) {
            generation += 1
            coordinator.cancelLocked()
        }
        assertFalse(retiring.await())

        // 3) Floor clears after floorTimeoutNanos even if time-pos never catches up.
        val landedShort = coordinator.seek(
            targetSeconds = 30.0,
            snapshotLocked = ::snapshot,
            submitCommandLocked = { gen, _, onDispatched ->
                onDispatched()
                launch { synchronized(lock) { coordinator.onSeekEventLocked(gen) } }
                true
            },
        )
        assertTrue(landedShort)
        nowNanos += 2_000_000_000L
        synchronized(lock) {
            assertTrue(coordinator.onMetricsUpdatedLocked(seeking = false, observedTimePos = 2.0))
            assertNull(coordinator.currentFloorLocked())
        }
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `cancellation before dispatch skips command while cancellation after dispatch preserves floor`() = runBlocking {
        val lock = Any()
        var nowNanos = 1_000_000_000L
        val coordinator = CachedSeekCoordinator(
            lock = lock,
            confirmTimeoutMillis = 80L,
            clockNanos = { nowNanos },
        )
        val cache = DemuxerCacheState(
            seekableRanges = listOf(CacheSeekableRange(10.0, 50.0)),
            cacheEndSeconds = 50.0,
        )
        fun snapshot() = CachedSeekSnapshot(true, 1L, 2.0, cache)

        // 1) Cancelled before command runs: queued command observes inactive waiter and skips dispatch.
        val queuedWaiter = CompletableDeferred<CompletableDeferred<Boolean>>()
        val firstJob = launch {
            coordinator.seek(
                targetSeconds = 20.0,
                snapshotLocked = ::snapshot,
                submitCommandLocked = { _, waiter, _ ->
                    queuedWaiter.complete(waiter)
                    true
                },
            )
        }
        val firstWaiter = queuedWaiter.await()
        firstJob.cancelAndJoin()
        synchronized(lock) {
            assertFalse(coordinator.isWaiterActiveLocked(firstWaiter))
            assertFalse(coordinator.isPendingLocked(seeking = false, observedTimePos = 2.0))
        }

        // 2) Cancelled AFTER dispatch: waiter stays armed so imminent MPV_EVENT_SEEK records the floor
        // and blocks a follow-up backward seek (15.0 < 25.0).
        val dispatched = CompletableDeferred<Unit>()
        val secondJob = launch {
            try {
                coordinator.seek(
                    targetSeconds = 25.0,
                    snapshotLocked = ::snapshot,
                    submitCommandLocked = { _, _, onDispatched ->
                        onDispatched()
                        dispatched.complete(Unit)
                        true
                    },
                )
            } catch (_: CancellationException) {
                throw CancellationException("superseded")
            }
        }
        dispatched.await()
        secondJob.cancelAndJoin()
        // Immediately behind dispatched target (15.0 <= 25.0) is rejected even before MPV_EVENT_SEEK.
        synchronized(lock) {
            assertFalse(coordinator.canSeekLocked(15.0, true, 2.0, cache))
            // Imminent MPV_EVENT_SEEK lands on the dispatched waiter and records floor = 25.0.
            coordinator.onSeekEventLocked(1L)
            assertEquals(25.0, coordinator.currentFloorLocked()!!, 0.0)
            assertFalse(coordinator.canSeekLocked(20.0, true, 2.0, cache))
            assertTrue(coordinator.canSeekLocked(30.0, true, 2.0, cache))
        }
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `small forward seek does not clear floor until seeking ends and time-pos updates`() = runBlocking {
        val lock = Any()
        val coordinator = CachedSeekCoordinator(lock = lock, confirmTimeoutMillis = 100L)
        val cache = DemuxerCacheState(
            seekableRanges = listOf(CacheSeekableRange(10.0, 50.0)),
            cacheEndSeconds = 50.0,
        )
        var timePos = 10.0
        fun snapshot() = CachedSeekSnapshot(true, 1L, timePos, cache)

        assertTrue(
            coordinator.seek(
                targetSeconds = 15.0,
                snapshotLocked = ::snapshot,
                submitCommandLocked = { gen, _, onDispatched ->
                    onDispatched()
                    launch { synchronized(lock) { coordinator.onSeekEventLocked(gen) } }
                    true
                },
            ),
        )
        // Even if PLAYBACK_RESTART arrives before seeking clears and before time-pos reaches 15,
        // floor remains set until seeking=false AND time-pos updated.
        synchronized(lock) {
            assertFalse(coordinator.onPlaybackRestartLocked(seeking = true, observedTimePos = timePos))
            assertTrue(coordinator.isPendingLocked(seeking = true, observedTimePos = timePos))
            // Suppose mpv landed slightly short at 13.5 due to stream constraints.
            timePos = 13.5
            assertFalse(coordinator.onMetricsUpdatedLocked(seeking = true, observedTimePos = timePos, timePosChanged = true))
            assertTrue(coordinator.onMetricsUpdatedLocked(seeking = false, observedTimePos = timePos))
            assertNull(coordinator.currentFloorLocked())
        }
    }
}
