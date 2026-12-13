package org.upscalerelay.android

import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.upscalerelay.client.PASSTHROUGH_MODEL
import org.upscalerelay.client.RelaySessionController
import org.upscalerelay.client.SessionState
import org.upscalerelay.player.mpv.MpvPlaybackState
import org.upscalerelay.protocol.LibraryNode

/**
 * Relay v1.0.0 multi-model `.multi.json` presets and server-side `max_height`
 * bounds against the real relay:
 * - capabilities advertise the preset with `multi == true`;
 * - an SD/HD file plays with the preset (`modelSkippedByBounds == false`);
 * - a 4K file opened with the preset or a 2x model receives
 *   `model_skipped_by_bounds == true`, displays "passthrough (above max resolution)",
 *   keeps the user's chosen model saved, and preserves that across a seek and
 *   quality restart;
 * - switching models mid-play restarts the session cleanly (including switching
 *   explicitly to `passthrough`, which drops the "(above max resolution)" tag).
 *
 * Needs `-e uhdMediaPath <2160p library file>`, `-e sdMediaPath <SD/1080p
 * library file>`, and optionally `-e preset <multi preset name>` (defaults to
 * the first advertised `multi == true` model), `-e model <single >1x model>`
 * (defaults to `2x_AnimeJaNai_HD_V3_Compact`), `-e auditHost`, `-e auditPort`.
 */
@RunWith(AndroidJUnit4::class)
class MultiModelAndBoundsDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val arguments get() = InstrumentationRegistry.getArguments()
    private val preferences by lazy { AppPreferencesStore(context) }

    // Bugs caught: 0, False positives: 0
    @Test
    fun multiModelPresetPlaysSdAndReportsBoundsSkipOn4k() {
        check(context.packageName.endsWith(".debug")) {
            "Build with -PcoinstallDebug=true before running the device tests"
        }
        val uhd = arguments.getString("uhdMediaPath")
        val sd = arguments.getString("sdMediaPath")
        assumeTrue("pass -e uhdMediaPath and -e sdMediaPath <library files>", !uhd.isNullOrBlank() && !sd.isNullOrBlank())

        launchOverKeyguard().use { scenario ->
            lateinit var model: RelayViewModel
            scenario.onActivity { model = ViewModelProvider(it)[RelayViewModel::class.java] }
            await("preferences", model) { it.preferencesLoaded }
            onMain {
                model.setHost(arguments.getString("auditHost") ?: "192.168.0.115")
                model.setPort(arguments.getString("auditPort") ?: "8590")
                model.setAutoPlayNext(false)
                model.connect()
            }
            await("connect", model, 30_000) { it.sessionState == SessionState.BROWSING && !it.busy }

            val models = model.ui.value.capabilities?.models.orEmpty()
            val presetInfo = arguments.getString("preset")?.let { wanted ->
                models.firstOrNull { it.name == wanted }
            } ?: models.firstOrNull { it.multi }
            checkNotNull(presetInfo) { "the server does not advertise a .multi.json preset: $models" }
            assertTrue("expected ${presetInfo.name} to have multi=true", presetInfo.multi)
            val preset = presetInfo.name

            val singleModel = arguments.getString("model") ?: "2x_AnimeJaNai_HD_V3_Compact"
            check(models.any { it.name == singleModel && !it.multi }) {
                "the server does not advertise single model $singleModel"
            }

            val tiers = model.ui.value.capabilities?.qualityOptions.orEmpty()
                .filter { it.androidSupported && it.id in RelaySessionController.ANDROID_HEVC_TIERS }
                .map { it.id }
            check(tiers.size >= 2) { "the server offers Android fewer than two quality tiers: $tiers" }
            val (restartTier, openTier) = tiers.takeLast(2)

            onMain {
                model.setModel(preset)
                model.setQualityTier(openTier)
            }
            assertEquals(preset, model.ui.value.selectedModel)

            // 1. SD/HD file plays with the multi-model preset active.
            open(model, sd!!)
            val sdState = model.ui.value
            val sdSession = requireNotNull(sdState.relaySession)
            assertEquals(preset, sdSession.model)
            assertFalse("SD file should not be skipped by bounds", sdSession.modelSkippedByBounds)
            assertTrue(sdState.sessionDescription, sdState.sessionDescription.startsWith("$preset · "))
            close(model)

            // 2. 4K file opened with the preset is skipped by server-side bounds.
            open(model, uhd!!)
            assertBoundsSkipped(model, preset)

            // Preserved across a seek.
            onMain { model.seekTo(SEEK_SECONDS) }
            awaitPlaying(model, "the seek on 4K") { !it.seeking && it.seekTargetSeconds == null }
            assertBoundsSkipped(model, preset)

            // Preserved across a quality restart.
            val beforeQuality = model.ui.value.session?.sessionId
            onMain { model.setQualityTier(restartTier) }
            awaitPlaying(model, "the quality restart on 4K") {
                it.session?.sessionId != beforeQuality && it.reconnecting == null
            }
            assertBoundsSkipped(model, preset)

            // 3. Switching explicitly to passthrough restarts and drops the "(above max resolution)" tag.
            val beforePassthrough = model.ui.value.session?.sessionId
            onMain { model.setModel(PASSTHROUGH_MODEL) }
            awaitPlaying(model, "switch to explicit passthrough") {
                it.session?.sessionId != beforePassthrough && it.reconnecting == null
            }
            val ptState = model.ui.value
            assertNotEquals(beforePassthrough, ptState.session?.sessionId)
            assertEquals(PASSTHROUGH_MODEL, ptState.relaySession?.model)
            assertTrue(ptState.sessionDescription, ptState.sessionDescription.startsWith("passthrough · "))

            // 4. Switching to a single >1x model restarts and reports bounds skip again.
            val beforeSingle = ptState.session?.sessionId
            onMain { model.setModel(singleModel) }
            awaitPlaying(model, "switch to $singleModel on 4K") {
                it.session?.sessionId != beforeSingle && it.reconnecting == null
            }
            assertBoundsSkipped(model, singleModel)
            close(model)
        }
    }

    private fun assertBoundsSkipped(model: RelayViewModel, chosen: String) {
        val state = model.ui.value
        val session = requireNotNull(state.relaySession)
        assertEquals(chosen, session.model)
        assertTrue("expected modelSkippedByBounds=true for 4K with $chosen", session.modelSkippedByBounds)
        assertTrue(
            state.sessionDescription,
            state.sessionDescription.startsWith("passthrough (above max resolution) · "),
        )
        assertEquals(chosen, state.selectedModel)
        assertEquals(chosen, runBlocking { preferences.snapshot() }.model)
    }

    private fun open(model: RelayViewModel, path: String) {
        onMain { model.openFile(LibraryNode(LibraryNode.Type.FILE, path.substringAfterLast('/'), path)) }
        awaitPlaying(model, "playback of $path", OPEN_TIMEOUT_MILLIS) { it.mpvMetrics.positionSeconds > 1.5 }
    }

    private fun close(model: RelayViewModel) {
        onMain { model.closePlayback() }
        await("close", model, 60_000) {
            it.playingPath == null && !it.busy && it.sessionState == SessionState.BROWSING
        }
    }

    private fun awaitPlaying(
        model: RelayViewModel,
        label: String,
        timeoutMillis: Long = 90_000,
        ready: (RelayUiState) -> Boolean,
    ) = await(label, model, timeoutMillis) {
        check(it.error == null) { it.error.toString() }
        it.playerState == MpvPlaybackState.PLAYING && !it.busy && ready(it)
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
                "model=${state.relaySession?.model} skipped=${state.relaySession?.modelSkippedByBounds} " +
                "desc=${state.sessionDescription} error=${state.error}",
        )
    }

    private companion object {
        const val SEEK_SECONDS = 60.0
        const val OPEN_TIMEOUT_MILLIS = 300_000L
    }
}
