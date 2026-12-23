package org.upscalerelay.android

import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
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
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The player and another app taking turns at the sound, as Android's audio
 * service arbitrates it. The other app is a second focus request of this
 * process, which the system treats the same. Needs no relay, only
 * audit-clip-150s.mp4 in the debug app's files directory.
 */
@RunWith(AndroidJUnit4::class)
class AudioFocusDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val preferences by lazy { AppPreferencesStore(context) }
    private val audio by lazy { context.getSystemService(AudioManager::class.java) }

    // Bugs caught: 0, False positives: 0
    @Test
    fun playTakesTheSoundBackAndEveryInterruptionPauses() = withClipPlaying { model ->
        val music = OtherApp(AudioManager.AUDIOFOCUS_GAIN)
        repeat(2) { round ->
            music.start()
            await("paused by the other app, round $round", model) { it.paused && it.mpvMetrics.paused }
            instrumentation.runOnMainSync { model.togglePaused() }
            await("plays again, round $round", model) { !it.paused && !it.mpvMetrics.paused }
            music.awaitLost()
        }

        val call = OtherApp(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        call.start()
        await("paused by the call", model) { it.paused && it.mpvMetrics.paused }
        call.stop()
        await("plays on after the call", model) { !it.paused && !it.mpvMetrics.paused }
    }

    private inner class OtherApp(gain: Int) {
        private val changes = CopyOnWriteArrayList<Int>()
        private val request = AudioFocusRequest.Builder(gain).setOnAudioFocusChangeListener { changes += it }.build()

        fun start() {
            changes.clear()
            assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(request))
        }

        fun stop() {
            audio.abandonAudioFocusRequest(request)
        }

        fun awaitLost() {
            val deadline = SystemClock.elapsedRealtime() + 5_000
            while (AudioManager.AUDIOFOCUS_LOSS !in changes) {
                assertTrue("the other app must be told to stop", SystemClock.elapsedRealtime() < deadline)
                SystemClock.sleep(20)
            }
        }
    }

    /** Plays the clip through the original-file fallback, which needs no relay, and closes it afterwards. */
    private fun withClipPlaying(body: (RelayViewModel) -> Unit) {
        check(context.packageName.endsWith(".debug")) {
            "Build with -PcoinstallDebug=true before running the device tests"
        }
        val file = File(context.filesDir, "audit-clip-150s.mp4")
        assumeTrue("push audit-clip-150s.mp4 into the debug app's files directory", file.isFile)
        val original = runBlocking { preferences.snapshot() }
        FakeRelay().use { relay ->
            launchOverKeyguard().use { scenario ->
                lateinit var model: RelayViewModel
                scenario.onActivity { model = ViewModelProvider(it)[RelayViewModel::class.java] }
                fun onMain(action: () -> Unit) = instrumentation.runOnMainSync(action)
                try {
                    await("preferences", model) { it.preferencesLoaded }
                    onMain {
                        model.setHost("127.0.0.1")
                        model.setPort(relay.port.toString())
                        model.setAutoPlayNext(false)
                        model.connect()
                    }
                    await("connect", model) {
                        it.sessionState == SessionState.BROWSING && !it.busy && it.capabilities != null
                    }
                    onMain { model.openLocalDocument(Uri.fromFile(file).toString()) }
                    await("refused by the relay", model) { !it.busy && it.error != null && it.playingPath != null }
                    onMain { model.playLocalFallback() }
                    await("playback", model) {
                        it.directLocalFallback && it.playerState == MpvPlaybackState.PLAYING &&
                            it.mpvMetrics.positionSeconds > 1.0
                    }
                    body(model)
                } finally {
                    onMain { model.closePlayback() }
                    await("close", model) { it.playingPath == null && !it.directLocalFallback }
                    runBlocking {
                        preferences.setHost(original.host)
                        preferences.setPort(original.port)
                        preferences.setAutoPlayNext(original.autoPlayNext)
                    }
                }
            }
        }
    }

    private fun await(label: String, model: RelayViewModel, ready: (RelayUiState) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 30_000
        while (!ready(model.ui.value)) {
            check(SystemClock.elapsedRealtime() < deadline) {
                val state = model.ui.value
                "Timed out: $label; paused=${state.paused} player=${state.playerState} error=${state.error}"
            }
            SystemClock.sleep(20)
        }
    }
}
