package org.upscalerelay.android

import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.upscalerelay.client.SessionState
import org.upscalerelay.player.mpv.MpvPlaybackState
import org.upscalerelay.protocol.LibraryNode
import kotlin.math.abs

/**
 * End-to-end device test for cached forward seeks against a live relay server.
 *
 * Verifies on real libmpv + MediaCodec + loopback TCP:
 * 1. A forward seek inside mpv's demuxer cache keeps the active epoch, lands
 *    accurately with audio in sync, and retains the remaining forward cache.
 * 2. A second forward seek inside the cache while paused also keeps the epoch
 *    and stays paused at the target.
 * 3. A backward seek falls back to a relay-protocol seek (new epoch) while
 *    preserving pause state.
 * 4. A forward seek past the cached tail also falls back to a relay seek.
 *
 * Pass `-e auditMediaPath <library file of 10+ minutes>`, `-e auditHost`, and
 * `-e auditPort` when it is not 8590.
 */
@RunWith(AndroidJUnit4::class)
class CachedForwardSeekDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val arguments get() = InstrumentationRegistry.getArguments()
    private val preferences by lazy { AppPreferencesStore(context) }

    // Bugs caught: 0, False positives: 1 (a busy server without a GPU took over a minute to fill the cache)
    @Test
    fun forwardSeekInsideCacheKeepsEpochAcrossPlayAndPauseAndFallsBackOutsideCache() {
        check(context.packageName.endsWith(".debug")) {
            "Build with -PcoinstallDebug=true before running the device tests"
        }
        val path = arguments.getString("auditMediaPath")
        assumeTrue("pass -e auditMediaPath <server-library file>", !path.isNullOrBlank())
        val host = requiredRelayHost()
        val original = runBlocking { preferences.snapshot() }
        try {
            launchOverKeyguard().use { scenario ->
                lateinit var model: RelayViewModel
                scenario.onActivity { model = ViewModelProvider(it)[RelayViewModel::class.java] }
                await("preferences", model) { it.preferencesLoaded }
                onMain {
                    model.setHost(host)
                    model.setPort(arguments.getString("auditPort") ?: "8590")
                    model.setAutoPlayNext(false)
                    model.setModel("passthrough")
                    model.setQualityTier(relayTier())
                    model.connect()
                }
                await("connect", model, 30_000) { it.sessionState == SessionState.BROWSING && !it.busy }
                onMain {
                    model.openFile(LibraryNode(LibraryNode.Type.FILE, path!!.substringAfterLast('/'), path))
                }
                await("initial playback", model, 90_000) {
                    it.playerState == MpvPlaybackState.PLAYING && !it.busy &&
                        it.mpvMetrics.positionSeconds > 1.0 && !it.seeking
                }
                // Start cleanly near the beginning regardless of saved history.
                onMain { model.seekTo(5.0, allowCache = false) }
                awaitSettledNear(model, 5.0, tolerance = 10.0)

                // Wait until mpv has at least 35 s cached ahead so two forward seeks
                // clearly reside inside seekable-ranges. A server without a GPU is
                // not much faster than the playback.
                await("35 s forward cache", model, 240_000) {
                    check(it.error == null) { it.error.toString() }
                    it.mpvMetrics.cacheDurationMillis >= 35_000L
                }
                val beforePlaySeek = model.ui.value
                val initialEpoch = requireNotNull(beforePlaySeek.session).epoch
                val playTarget = beforePlaySeek.mpvMetrics.positionSeconds + 12.0
                Log.i(TAG, "PLAYING cached seek from ${beforePlaySeek.mpvMetrics.positionSeconds} to $playTarget (epoch=$initialEpoch cacheMs=${beforePlaySeek.mpvMetrics.cacheDurationMillis})")

                // 1) Playing forward seek inside cache: epoch stays unchanged, cache remains, audio follows.
                onMain { model.seekTo(playTarget) }
                awaitSettledNear(model, playTarget, tolerance = 3.0)
                val afterPlaySeek = model.ui.value
                assertEquals("playing cached forward seek must keep epoch", initialEpoch, afterPlaySeek.session?.epoch)
                assertFalse("playing cached seek must stay unpaused", afterPlaySeek.paused)
                assertTrue(
                    "remaining cache should stay populated after cached seek (got ${afterPlaySeek.mpvMetrics.cacheDurationMillis} ms)",
                    afterPlaySeek.mpvMetrics.cacheDurationMillis >= 10_000L,
                )
                SystemClock.sleep(1_500)
                val synced = model.ui.value.mpvMetrics
                assertTrue(
                    "audio should stay in sync after cached seek (auxTracks=${afterPlaySeek.session?.auxTracks} avsync=${synced.avSyncSeconds}s audioPts=${synced.audioPtsSeconds}s)",
                    synced.audioPtsSeconds > 0.0 && abs(synced.avSyncSeconds) < 0.5,
                )

                // Ensure enough forward cache is still buffered before pausing (pausing
                // pauses the server pipeline too) so the 10 s paused seek stays in cache.
                await("15 s forward cache before paused seek", model, 120_000) {
                    check(it.error == null) { it.error.toString() }
                    it.mpvMetrics.cacheDurationMillis >= 15_000L
                }

                // 2) Paused forward seek inside cache: epoch stays unchanged and playback stays paused.
                onMain { model.togglePaused() }
                await("paused", model, 10_000) { it.paused && it.mpvMetrics.paused }
                val beforePauseSeek = model.ui.value
                val pauseTarget = beforePauseSeek.mpvMetrics.positionSeconds + 10.0
                Log.i(TAG, "PAUSED cached seek from ${beforePauseSeek.mpvMetrics.positionSeconds} to $pauseTarget (epoch=$initialEpoch cacheMs=${beforePauseSeek.mpvMetrics.cacheDurationMillis})")
                onMain { model.seekTo(pauseTarget) }
                awaitSettledNear(model, pauseTarget, tolerance = 3.0)
                val afterPauseSeek = model.ui.value
                assertEquals("paused cached forward seek must keep epoch", initialEpoch, afterPauseSeek.session?.epoch)
                assertTrue("paused cached seek must stay paused", afterPauseSeek.paused && afterPauseSeek.mpvMetrics.paused)

                // 3) Backward seek falls back to relay-protocol seek (new epoch) while staying paused.
                val backTarget = (pauseTarget - 15.0).coerceAtLeast(1.0)
                Log.i(TAG, "BACKWARD relay seek to $backTarget (epoch=$initialEpoch)")
                onMain { model.seekTo(backTarget) }
                await("backward relay seek", model, 60_000) {
                    check(it.error == null) { it.error.toString() }
                    (it.session?.epoch ?: -1) > initialEpoch &&
                        !it.seeking && it.seekTargetSeconds == null &&
                        it.playerState == MpvPlaybackState.PLAYING &&
                        abs(it.mpvMetrics.positionSeconds - backTarget) < 10.0
                }
                val afterBackSeek = model.ui.value
                assertTrue("backward seek while paused must stay paused", afterBackSeek.paused && afterBackSeek.mpvMetrics.paused)

                // 4) Forward seek far past the cached tail falls back to relay-protocol seek.
                val sessionBeforeFar = requireNotNull(afterBackSeek.session)
                val epochBeforeFar = sessionBeforeFar.epoch
                val duration = sessionBeforeFar.durationSeconds ?: Double.MAX_VALUE
                val cachedTail = afterBackSeek.mpvMetrics.positionSeconds +
                    afterBackSeek.mpvMetrics.cacheDurationMillis / 1000.0
                val farTarget = maxOf(backTarget + 300.0, cachedTail + 60.0)
                    .coerceAtMost((duration - 30.0).coerceAtLeast(backTarget + 60.0))
                check(farTarget > cachedTail + 30.0) {
                    "auditMediaPath is too short ($duration s) for a far forward seek past cached tail $cachedTail s"
                }
                Log.i(TAG, "FAR forward relay seek to $farTarget (epoch=$epochBeforeFar)")
                onMain { model.seekTo(farTarget) }
                await("far forward relay seek", model, 60_000) {
                    check(it.error == null) { it.error.toString() }
                    (it.session?.epoch ?: -1) > epochBeforeFar &&
                        !it.seeking && it.seekTargetSeconds == null &&
                        it.playerState == MpvPlaybackState.PLAYING &&
                        abs(it.mpvMetrics.positionSeconds - farTarget) < 10.0
                }

                onMain { model.closePlayback() }
                await("close", model, 60_000) {
                    it.playingPath == null && !it.busy && it.sessionState == SessionState.BROWSING
                }
            }
        } finally {
            runBlocking {
                preferences.setHost(original.host)
                preferences.setPort(original.port)
                preferences.setAutoPlayNext(original.autoPlayNext)
                preferences.setModel(original.model)
                preferences.setQualityTier(original.qualityTier)
            }
        }
    }

    private fun awaitSettledNear(model: RelayViewModel, expected: Double, tolerance: Double) {
        await("settled near $expected", model, 60_000) {
            check(it.error == null) { it.error.toString() }
            !it.seeking && it.seekTargetSeconds == null &&
                it.playerState == MpvPlaybackState.PLAYING &&
                abs(it.mpvMetrics.positionSeconds - expected) < tolerance
        }
    }

    private fun onMain(action: () -> Unit) = instrumentation.runOnMainSync(action)

    private fun await(
        label: String,
        model: RelayViewModel,
        timeoutMillis: Long = 20_000,
        ready: (RelayUiState) -> Boolean,
    ) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        while (SystemClock.elapsedRealtime() < deadline) {
            if (ready(model.ui.value)) return
            SystemClock.sleep(20)
        }
        val state = model.ui.value
        error(
            "Timed out: $label; session=${state.sessionState} epoch=${state.session?.epoch} " +
                "player=${state.playerState} seeking=${state.seeking} target=${state.seekTargetSeconds} " +
                "position=${state.mpvMetrics.positionSeconds} cacheMs=${state.mpvMetrics.cacheDurationMillis} " +
                "error=${state.error}",
        )
    }

    private companion object {
        const val TAG = "CachedSeekDeviceTest"
    }
}
