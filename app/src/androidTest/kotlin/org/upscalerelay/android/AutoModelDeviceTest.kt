package org.upscalerelay.android

import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.upscalerelay.client.PASSTHROUGH_MODEL
import org.upscalerelay.client.RelaySessionController
import org.upscalerelay.client.SessionState
import org.upscalerelay.player.mpv.MpvPlaybackState
import org.upscalerelay.protocol.LibraryNode
import java.net.HttpURLConnection
import java.net.URL

/**
 * Relay v1.2.0 Auto virtual model validation against the live server:
 * - capabilities advertise `Auto` first with `auto == true`, `multi == false`,
 *   `scaleFactor == null`, and `supportingLabel() == null`;
 * - a fresh install (empty saved model) defaults to `Auto` and saves it, while
 *   an existing saved model is preserved across reconnect;
 * - SD, HD, and 4K files all open and play smoothly on `Auto` with plain
 *   `Auto · …` in the now-playing description and `modelSkippedByBounds == false`
 *   (including when Auto's "above" range resolves to passthrough on 4K), while
 *   `GET /status` reports `sessions[].pipeline.auto`;
 * - seeking on Auto and switching mid-play between Auto and `passthrough` keep
 *   clean session state and accurate `/status` `pipeline.auto` reporting.
 *
 * Needs `-e sdMediaPath`, `-e hdMediaPath`, `-e uhdMediaPath` (library paths),
 * and optionally `-e auditHost`, `-e auditPort`.
 */
@RunWith(AndroidJUnit4::class)
class AutoModelDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val arguments get() = InstrumentationRegistry.getArguments()
    private val preferences by lazy { AppPreferencesStore(context) }

    // Bugs caught: 0, False positives: 0
    @Test
    fun autoModelDefaultsOnFreshInstallAndPlaysAcrossRanges() {
        check(context.packageName.endsWith(".debug")) {
            "Build with -PcoinstallDebug=true before running the device tests"
        }
        val sd = arguments.getString("sdMediaPath")
        val hd = arguments.getString("hdMediaPath")
        val uhd = arguments.getString("uhdMediaPath")
        assumeTrue(
            "pass -e sdMediaPath, -e hdMediaPath, and -e uhdMediaPath <library files>",
            !sd.isNullOrBlank() && !hd.isNullOrBlank() && !uhd.isNullOrBlank(),
        )
        val host = arguments.getString("auditHost") ?: "192.168.0.115"
        val port = arguments.getString("auditPort") ?: "8590"

        // Simulate a fresh install with no saved model before launching the Activity.
        runBlocking { preferences.setModel("") }

        launchOverKeyguard().use { scenario ->
            lateinit var model: RelayViewModel
            scenario.onActivity { model = ViewModelProvider(it)[RelayViewModel::class.java] }
            await("preferences", model) { it.preferencesLoaded }
            onMain {
                model.setHost(host)
                model.setPort(port)
                model.setAutoPlayNext(false)
                model.connect()
            }
            await("connect", model, 30_000) { it.sessionState == SessionState.BROWSING && !it.busy }

            val caps = requireNotNull(model.ui.value.capabilities)
            val autoInfo = caps.models.firstOrNull()
            requireNotNull(autoInfo) { "server advertised no models" }
            assertEquals("Auto", autoInfo.name)
            assertTrue("expected first model to have auto=true: $autoInfo", autoInfo.auto)
            assertFalse("expected Auto to have multi=false", autoInfo.multi)
            assertNull("expected Auto to have null scaleFactor", autoInfo.scaleFactor)
            assertNull("expected Auto supportingLabel to be null", autoInfo.supportingLabel())
            assertEquals("Auto", caps.phaseOneModel)

            // Fresh install adopts and persists Auto.
            assertEquals("Auto", model.ui.value.selectedModel)
            assertEquals("Auto", runBlocking { preferences.snapshot() }.model)

            // Existing saved model is kept on reconnect rather than overwritten with Auto.
            onMain {
                model.setModel(PASSTHROUGH_MODEL)
                model.connect()
            }
            await("reconnect with saved model", model, 30_000) {
                it.sessionState == SessionState.BROWSING && !it.busy
            }
            assertEquals(PASSTHROUGH_MODEL, model.ui.value.selectedModel)
            assertEquals(PASSTHROUGH_MODEL, runBlocking { preferences.snapshot() }.model)

            val tiers = caps.qualityOptions
                .filter { it.androidSupported && it.id in RelaySessionController.ANDROID_HEVC_TIERS }
                .map { it.id }
            check(tiers.isNotEmpty()) { "no Android HEVC quality tier advertised: ${caps.qualityOptions}" }
            val tier = tiers.last()

            onMain {
                model.setModel("Auto")
                model.setQualityTier(tier)
            }
            assertEquals("Auto", model.ui.value.selectedModel)

            // 1. SD media on Auto.
            open(model, sd!!)
            val sdSession = assertAutoPlaying(model, host, port, "sd")
            assertFalse(
                "expected SD Auto range to have a finite range_max_height: $sdSession",
                sdSession.isNull("range_max_height"),
            )
            close(model)

            // 2. HD media on Auto, plus seek and mid-play switches to/from passthrough.
            open(model, hd!!)
            val hdSession = assertAutoPlaying(model, host, port, "hd")
            assertFalse(
                "expected HD Auto range to have a finite range_max_height: $hdSession",
                hdSession.isNull("range_max_height"),
            )

            onMain { model.seekTo(SEEK_SECONDS) }
            awaitPlaying(model, "seek on Auto HD") { !it.seeking && it.seekTargetSeconds == null }
            assertAutoPlaying(model, host, port, "hd-after-seek")

            val beforePassthrough = model.ui.value.session?.sessionId
            onMain { model.setModel(PASSTHROUGH_MODEL) }
            awaitPlaying(model, "switch mid-play from Auto to passthrough") {
                it.session?.sessionId != beforePassthrough && it.reconnecting == null
            }
            val ptState = model.ui.value
            val ptSession = requireNotNull(ptState.relaySession)
            assertNotEquals(beforePassthrough, ptSession.sessionId)
            assertEquals(PASSTHROUGH_MODEL, ptSession.model)
            assertTrue(ptState.sessionDescription, ptState.sessionDescription.startsWith("passthrough · "))
            val ptPipeline = fetchSessionPipeline(host, port, ptSession.sessionId)
            assertFalse("passthrough session must not carry pipeline.auto: $ptPipeline", ptPipeline.has("auto"))

            val beforeAutoAgain = ptSession.sessionId
            onMain { model.setModel("Auto") }
            awaitPlaying(model, "switch mid-play from passthrough back to Auto") {
                it.session?.sessionId != beforeAutoAgain && it.reconnecting == null
            }
            assertNotEquals(beforeAutoAgain, model.ui.value.session?.sessionId)
            assertAutoPlaying(model, host, port, "hd-back-to-auto")
            close(model)

            // 3. 4K media on Auto: stays plain "Auto · …" with modelSkippedByBounds == false.
            open(model, uhd!!)
            val uhdSession = assertAutoPlaying(model, host, port, "uhd")
            assertTrue(
                "expected 4K to use Auto's final \"above\" range: $uhdSession",
                uhdSession.isNull("range_max_height"),
            )
            close(model)
        }
    }

    private fun assertAutoPlaying(
        model: RelayViewModel,
        host: String,
        port: String,
        label: String,
    ): JSONObject {
        val state = model.ui.value
        val session = requireNotNull(state.relaySession)
        assertEquals("Auto", session.model)
        assertFalse("Auto session [$label] should not report modelSkippedByBounds", session.modelSkippedByBounds)
        assertTrue(
            "expected plain Auto description for [$label], got ${state.sessionDescription}",
            state.sessionDescription.startsWith("Auto · "),
        )
        assertEquals("Auto", state.selectedModel)
        val pipeline = fetchSessionPipeline(host, port, session.sessionId)
        val autoBlock = pipeline.optJSONObject("auto")
        assertNotNull("expected /status pipeline.auto for [$label]: $pipeline", autoBlock)
        assertTrue(
            "expected non-blank pipeline.auto.model for [$label]: $autoBlock",
            autoBlock!!.optString("model").isNotBlank(),
        )
        val stages = pipeline.optJSONArray("active_stages")?.toString() ?: "[]"
        Log.i(
            TAG,
            "[$label] session=${session.sessionId} downlink=${session.downlinkWidth}x${session.downlinkHeight} " +
                "auto=$autoBlock active_stages=$stages desc=${state.sessionDescription}",
        )
        return autoBlock
    }

    private fun fetchSessionPipeline(host: String, port: String, sessionId: String): JSONObject {
        val conn = URL("http://$host:$port/status").openConnection() as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        try {
            assertEquals(200, conn.responseCode)
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val sessions = JSONObject(body).getJSONArray("sessions")
            for (i in 0 until sessions.length()) {
                val entry = sessions.getJSONObject(i)
                if (entry.getString("id") == sessionId) {
                    return entry.getJSONObject("pipeline")
                }
            }
            error("session $sessionId not listed in /status: $body")
        } finally {
            conn.disconnect()
        }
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
        const val TAG = "AutoModelDeviceTest"
        const val SEEK_SECONDS = 60.0
        const val OPEN_TIMEOUT_MILLIS = 300_000L
    }
}
