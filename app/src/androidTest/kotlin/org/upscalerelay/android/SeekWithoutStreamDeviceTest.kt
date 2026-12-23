package org.upscalerelay.android

import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.upscalerelay.client.RelaySessionController
import org.upscalerelay.client.SessionState
import org.upscalerelay.player.mpv.MpvPlaybackState
import org.upscalerelay.protocol.LibraryNode

/**
 * A seek made while a settings restart has no stream to seek in is carried
 * out by the next one. A reconnect makes its stream the same way. Needs a
 * relay: `-e auditMediaPath <library file of 10+ minutes>`, `-e auditHost`,
 * `-e auditPort` when it is not 8590, and `-e auditTier` for a quality it can
 * make.
 */
@RunWith(AndroidJUnit4::class)
class SeekWithoutStreamDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val arguments get() = InstrumentationRegistry.getArguments()
    private val preferences by lazy { AppPreferencesStore(context) }

    // Bugs caught: 0, False positives: 0
    @Test
    fun theLastSeekDuringARestartIsWhereTheNextStreamPlays() {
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
                    model.setModel("passthrough")
                    model.setQualityTier(arguments.getString("auditTier") ?: "hevc-qp18")
                    model.connect()
                }
                await("connect", model, 30_000) { it.sessionState == SessionState.BROWSING && !it.busy }
                onMain { model.openFile(LibraryNode(LibraryNode.Type.FILE, path!!.substringAfterLast('/'), path)) }
                await("playback", model, 90_000) { it.settled() && it.mpvMetrics.positionSeconds > 1.0 }

                /** Restarts the stream and runs [meanwhile] on the main thread once it is [far] enough. */
                fun restart(far: (RelayUiState) -> Boolean = { true }, meanwhile: () -> Unit = {}): Double {
                    val fits = RelaySessionController.FIT_MODES
                    val left = model.ui.value.session?.sessionId
                    runBlocking(Dispatchers.Main) {
                        model.setFitMode(fits.first { it != model.ui.value.fitMode })
                        withTimeout(60_000) { model.ui.first { it.reconnecting != null && far(it) } }
                        assertEquals("the new stream is not there yet", left, model.ui.value.session?.sessionId)
                        meanwhile()
                    }
                    await("the next stream", model, 90_000) {
                        check(it.error == null) { it.error.toString() }
                        it.session?.sessionId != left && it.reconnecting == null && it.settled() &&
                            it.mpvMetrics.positionSeconds > 0.5
                    }
                    return model.ui.value.mpvMetrics.positionSeconds
                }

                assertEquals(
                    "the last of several seeks",
                    300.0,
                    restart {
                        model.seekTo(120.0)
                        model.previewSeek(300.0)
                        model.commitSeek()
                        assertEquals("the seek bar", 300.0, model.ui.value.userPositionSeconds(), 0.0)
                    },
                    TOLERANCE_SECONDS,
                )
                assertEquals(
                    "a seek after the new stream was sent to its start",
                    450.0,
                    restart(far = { it.sessionState == SessionState.SEEKING }) {
                        model.seekTo(450.0)
                        assertEquals("the seek bar", 450.0, model.ui.value.userPositionSeconds(), 0.0)
                    },
                    TOLERANCE_SECONDS,
                )
                assertEquals("without a seek", 450.0, restart(), 2 * TOLERANCE_SECONDS)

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
                preferences.setFitMode(original.fitMode)
            }
        }
    }

    private fun RelayUiState.settled() = playerState == MpvPlaybackState.PLAYING && !busy && !seeking &&
        seekTargetSeconds == null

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
                "seeking=${state.seeking} target=${state.seekTargetSeconds} reconnecting=${state.reconnecting} " +
                "position=${state.mpvMetrics.positionSeconds} error=${state.error}",
        )
    }

    private companion object {
        /** Keyframe spacing plus the seconds that play while the restart settles. */
        const val TOLERANCE_SECONDS = 12.0
    }
}
