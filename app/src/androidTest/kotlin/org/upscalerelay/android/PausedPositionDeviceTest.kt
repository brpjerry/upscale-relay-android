package org.upscalerelay.android

import android.content.Intent
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.upscalerelay.client.SessionState
import org.upscalerelay.player.mpv.MpvPlaybackState
import org.upscalerelay.protocol.LibraryNode

/**
 * A paused video that loses its picture (the app goes to the background) is
 * still where it was paused, while away and after coming back, and leaving the
 * app pauses a playing one. Needs a relay:
 * `-e auditMediaPath <library file of 5+ minutes>`, `-e auditHost`, `-e auditPort`
 * when it is not 8590, and `-e auditTier` for a quality it can make.
 */
@RunWith(AndroidJUnit4::class)
class PausedPositionDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val arguments get() = InstrumentationRegistry.getArguments()
    private val preferences by lazy { AppPreferencesStore(context) }

    // Bugs caught: 0, False positives: 0
    @Test
    fun aPausedVideoIsStillThereAfterLeavingTheApp() {
        check(context.packageName.endsWith(".debug")) {
            "Build with -PcoinstallDebug=true before running the device tests"
        }
        val path = arguments.getString("auditMediaPath")
        val host = arguments.getString("auditHost")
        assumeTrue("pass -e auditMediaPath <server-library file>", !path.isNullOrBlank())
        assumeTrue("pass -e auditHost <relay server>", !host.isNullOrBlank())
        val original = runBlocking { preferences.snapshot() }
        try {
            launchOverKeyguard().use { scenario ->
                lateinit var model: RelayViewModel
                scenario.onActivity { model = ViewModelProvider(it)[RelayViewModel::class.java] }
                await("preferences", model) { it.preferencesLoaded }
                onMain {
                    model.setHost(host!!)
                    model.setPort(arguments.getString("auditPort") ?: "8590")
                    model.setAutoPlayNext(false)
                    model.setSkipSeconds(DEFAULT_SKIP_SECONDS)
                    model.setModel("passthrough")
                    model.setQualityTier(arguments.getString("auditTier") ?: "hevc-qp18")
                    model.connect()
                }
                await("connect", model, 30_000) { it.sessionState == SessionState.BROWSING && !it.busy }
                onMain {
                    model.openFile(LibraryNode(LibraryNode.Type.FILE, path!!.substringAfterLast('/'), path))
                }
                await("playback", model, 90_000) { it.settled() && it.mpvMetrics.positionSeconds > 1.0 }
                onMain { model.seekTo(START_SECONDS) }
                await("start", model, 60_000) { it.settled() && it.mpvMetrics.positionSeconds > START_SECONDS }
                onMain { model.togglePaused() }
                await("pause", model) { it.paused && it.mpvMetrics.paused }
                SystemClock.sleep(TICK_MILLIS)
                val pausedAt = model.ui.value.userPositionSeconds()

                fun leave() {
                    scenario.onActivity { it.moveTaskToBack(true) }
                    awaitForeground(false)
                }
                fun comeBack() {
                    context.startActivity(
                        Intent(context, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                    )
                    awaitForeground(true)
                }
                repeat(2) {
                    leave()
                    holdsAt(pausedAt, model, "away")
                    comeBack()
                    holdsAt(pausedAt, model, "back")
                    // The held position covers for the picture: ask for that too.
                    await("picture", model, 60_000) {
                        it.settled() && it.mpvMetrics.paused && model.playerEngine.misplacedPause() == null
                    }
                    assertTrue("still paused", model.ui.value.paused)
                    assertEquals("picture", pausedAt, model.ui.value.mpvMetrics.positionSeconds, 0.5)
                }

                // Play while the picture is on its way, and as soon as it is
                // there, wherever mpv put it.
                val moments = mapOf<String, () -> Boolean>(
                    "before the picture" to { model.playerEngine.misplacedPause(beforePlaying = true) != null },
                    "with the picture" to { model.playerEngine.misplacedPause() != null },
                )
                var pausedAgainAt = pausedAt
                moments.forEach { (moment, reached) ->
                    leave()
                    SystemClock.sleep(TICK_MILLIS)
                    comeBack()
                    val settles = SystemClock.elapsedRealtime() + 3 * TICK_MILLIS
                    while (!reached() && !model.ui.value.seeking && SystemClock.elapsedRealtime() < settles) {
                        SystemClock.sleep(5)
                    }
                    onMain { model.togglePaused() }
                    await("play $moment", model, 60_000) { it.settled() && !it.mpvMetrics.paused }
                    // Whatever moves it does so by now.
                    SystemClock.sleep(TICK_MILLIS)
                    val playsAt = model.ui.value.mpvMetrics.positionSeconds
                    assertEquals("played $moment", pausedAgainAt, playsAt, 3.0)
                    onMain { model.togglePaused() }
                    await("pause after playing $moment", model) { it.paused && it.mpvMetrics.paused }
                    SystemClock.sleep(TICK_MILLIS)
                    pausedAgainAt = model.ui.value.userPositionSeconds()
                }

                onMain { model.skip(1) }
                val skip = model.ui.value.skipSeconds
                assertEquals("a skip starts at the pause", pausedAgainAt + skip, model.ui.value.userPositionSeconds(), 0.5)
                await("skip", model, 60_000) { it.settled() }
                onMain { model.togglePaused() }
                await("play", model, 60_000) { it.mpvMetrics.positionSeconds > pausedAgainAt + skip + 1.0 }
                assertEquals("playing goes on there", pausedAgainAt + skip, model.ui.value.mpvMetrics.positionSeconds, 5.0)

                // Nothing plays out of sight, whatever a headset asks for.
                val session = model.ui.value.session
                val media = MediaController(context, PlaybackBridge.sessionToken!!)
                leave()
                await("the pause by leaving", model) { it.paused && it.mpvMetrics.paused }
                val leftAt = model.ui.value.userPositionSeconds()
                await("the media controls", model) { media.playbackState?.state == PlaybackState.STATE_PAUSED }
                assertEquals("no play button", 0L, media.playbackState!!.actions and PlaybackState.ACTION_PLAY)
                media.transportControls.play()
                media.transportControls.rewind()
                holdsAt(leftAt, model, "away after playing")
                assertTrue("paused by leaving", model.ui.value.paused)
                assertEquals("nothing reloads out of sight", session, model.ui.value.session)
                comeBack()
                holdsAt(leftAt, model, "back after playing")
                await("play again", model) { media.playbackState!!.actions and PlaybackState.ACTION_PLAY != 0L }
                media.transportControls.play()
                await("playing again", model, 60_000) { it.settled() && !it.mpvMetrics.paused }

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
                preferences.setSkipSeconds(original.skipSeconds)
                preferences.setModel(original.model)
                preferences.setQualityTier(original.qualityTier)
            }
        }
    }

    private fun RelayUiState.settled() = playerState == MpvPlaybackState.PLAYING && !busy && !seeking &&
        seekTargetSeconds == null

    /** For as long as mpv takes to restart its decoder, and longer. */
    private fun holdsAt(expected: Double, model: RelayViewModel, label: String) {
        val end = SystemClock.elapsedRealtime() + 5 * TICK_MILLIS
        while (SystemClock.elapsedRealtime() < end) {
            assertEquals("position while $label", expected, model.ui.value.userPositionSeconds(), 0.5)
            SystemClock.sleep(50)
        }
    }

    private fun awaitForeground(expected: Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) != expected) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out: app in the foreground = $expected" }
            SystemClock.sleep(20)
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
            "Timed out: $label; session=${state.sessionState} player=${state.playerState} " +
                "seeking=${state.seeking} target=${state.seekTargetSeconds} " +
                "position=${state.mpvMetrics.positionSeconds} error=${state.error}",
        )
    }

    private companion object {
        const val START_SECONDS = 63.0

        /** The view model reads mpv's position once a second. */
        const val TICK_MILLIS = 1_000L
    }
}
