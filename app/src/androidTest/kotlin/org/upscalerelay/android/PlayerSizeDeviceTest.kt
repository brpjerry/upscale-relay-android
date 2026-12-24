package org.upscalerelay.android

import android.app.KeyguardManager
import android.app.PictureInPictureParams
import android.content.Intent
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.upscalerelay.client.SessionState
import org.upscalerelay.player.mpv.MpvPlaybackState
import org.upscalerelay.protocol.LibraryNode
import org.upscalerelay.protocol.SessionInfo

/**
 * Which size a stream is made for, and when a new size makes it anew. Needs
 * an unlocked device and a relay: `-e auditMediaPath <library file>`,
 * `-e auditHost`, `-e auditPort` when it is not 8590, and `-e auditTier` for a
 * quality it can make.
 */
@RunWith(AndroidJUnit4::class)
class PlayerSizeDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val arguments get() = InstrumentationRegistry.getArguments()
    private val preferences by lazy { AppPreferencesStore(context) }

    // Bugs caught: 0, False positives: 0
    @Test
    fun aStreamMadeInPictureInPictureFitsTheFullPlayer() = withPlayer { scenario, model, full ->
        scenario.onActivity {
            assertTrue(it.enterPictureInPictureMode(PictureInPictureParams.Builder().build()))
        }
        await("Picture-in-Picture", model) { it.playerWindow == PlayerWindow.PICTURE_IN_PICTURE }
        keepsPlaying(full, model, "entering")

        // Any new session will do: a reconnect and the next file ask for their size the same way.
        val algorithm = model.ui.value.capabilities!!.resizeAlgorithms.first { it.isNotEmpty() }
        onMain { model.setResizeAlgorithm(algorithm) }
        val inPip = playing(model, after = full)
        assertEquals("made in Picture-in-Picture", full.size(), inPip.size())

        comeBack()
        await("full screen", model) { it.playerWindow == PlayerWindow.FULL_SCREEN }
        keepsPlaying(inPip, model, "leaving")
    }

    /** As after split screen. The new stream needs a Surface, so it waits until the player is on screen. */
    // Bugs caught: 0, False positives: 2
    // (Both on a busy emulator: it wanted a second of playback within four seconds, and it made the
    // player larger before leaving, so that the reload could begin before the app was out of sight.)
    @Test
    fun aStreamMadeForASmallerPlayerIsMadeAnewOnceInSight() = withPlayer { scenario, model, full ->
        val display = model.ui.value.display
        val algorithm = model.ui.value.capabilities!!.resizeAlgorithms.first { it.isNotEmpty() }
        onMain { model.updateDisplaySize(display.width / 2, display.height / 2) }
        keepsPlaying(full, model, "shrinking")
        onMain { model.setResizeAlgorithm(algorithm) }
        val small = playing(model, after = full)
        assertTrue("${small.size()} is smaller than ${full.size()}", small.downlinkWidth < full.downlinkWidth)

        scenario.onActivity { it.moveTaskToBack(true) }
        await("the pause by leaving", model) { it.paused && it.mpvMetrics.paused }
        onMain { model.updateDisplaySize(display.width, display.height) }
        keepsPlaying(small, model, "growing out of sight", inSight = false)
        comeBack()
        assertEquals(full.size(), playing(model, after = small).size())
    }

    /** Runs [body] with a server video playing in full screen. */
    private fun withPlayer(body: (ActivityScenario<MainActivity>, RelayViewModel, SessionInfo) -> Unit) {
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
                check(!context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) { "unlock the device" }
                lateinit var model: RelayViewModel
                scenario.onActivity { model = ViewModelProvider(it)[RelayViewModel::class.java] }
                await("preferences", model) { it.preferencesLoaded }
                onMain {
                    model.setHost(host!!)
                    model.setPort(arguments.getString("auditPort") ?: "8590")
                    model.setAutoPlayNext(false)
                    model.setResizeAlgorithm("")
                    model.setModel("passthrough")
                    model.setQualityTier(arguments.getString("auditTier") ?: "hevc-qp18")
                    model.connect()
                }
                await("connect", model, 30_000) { it.sessionState == SessionState.BROWSING && !it.busy }
                onMain { model.openFile(LibraryNode(LibraryNode.Type.FILE, path!!.substringAfterLast('/'), path)) }
                body(scenario, model, playing(model, after = null))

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
                preferences.setResizeAlgorithm(original.resizeAlgorithm)
                preferences.setModel(original.model)
                preferences.setQualityTier(original.qualityTier)
            }
        }
    }

    private fun comeBack() = context.startActivity(
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
    )

    /**
     * [session] goes on undisturbed for longer than the player waits before it restarts a stream: playing, or
     * paused while the app is out of sight.
     */
    private fun keepsPlaying(session: SessionInfo, model: RelayViewModel, label: String, inSight: Boolean = true) {
        val from = model.ui.value.mpvMetrics.positionSeconds
        val end = SystemClock.elapsedRealtime() + SETTLE_MILLIS
        while (SystemClock.elapsedRealtime() < end) {
            val state = model.ui.value
            assertEquals("$label reloads nothing", session, state.session)
            assertNull("$label restarts nothing", state.reconnecting)
            assertNull(label, state.error)
            SystemClock.sleep(20)
        }
        assertEquals("$label: paused", !inSight, model.ui.value.paused)
        if (inSight) {
            // A slow device may need longer than the time above.
            await("$label: the picture advances", model) { it.mpvMetrics.positionSeconds > from + 1 }
            assertEquals("$label reloads nothing", session, model.ui.value.session)
        } else {
            assertEquals("$label: holds its position", from, model.ui.value.mpvMetrics.positionSeconds, 0.6)
        }
    }

    private fun SessionInfo.size() = "${downlinkWidth}x$downlinkHeight"

    /** The session that plays, once it is another one than [after]. */
    private fun playing(model: RelayViewModel, after: SessionInfo?): SessionInfo {
        await("playback", model, 90_000) {
            check(it.error == null) { it.error.toString() }
            it.session != null && it.session?.sessionId != after?.sessionId && it.reconnecting == null && !it.busy &&
                it.playerState == MpvPlaybackState.PLAYING && it.mpvMetrics.positionSeconds > 0.5
        }
        return model.ui.value.session!!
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
            "Timed out: $label; session=${state.sessionState} player=${state.playerState} window=${state.playerWindow} " +
                "display=${state.display} reconnecting=${state.reconnecting} error=${state.error}",
        )
    }

    private companion object {
        /** Longer than the player waits before it restarts a stream for a larger window. */
        const val SETTLE_MILLIS = 4_000L
    }
}
