package org.upscalerelay.android

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.upscalerelay.client.PlaybackSession
import org.upscalerelay.client.SessionState
import org.upscalerelay.client.hasStream
import org.upscalerelay.protocol.SessionInfo

/** Play, pause and seek pressed at moments when there is no stream to act on. */
class PlaybackControlTest {
    private val ui = MutableStateFlow(RelayUiState(playingPath = "show.mkv"))
    private var published: FakeSession? = null
    private val player = mutableListOf<Boolean>()
    private val control = PlaybackControl(ui, { published }, { player += it })

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a pause while the video opens holds it on its first frame`() {
        control.togglePaused()
        assertTrue(ui.value.paused)
        assertNull(ui.value.error)

        val session = publish()
        assertEquals(true, session.startedPaused)
        assertEquals("the player starts paused too", true, player.last())
        control.togglePaused()
        assertEquals(listOf(false), session.asked)
        assertEquals(false, player.last())
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a video opened without a pause, or with one taken back, plays`() {
        assertEquals(false, publish().startedPaused)
        published = null
        control.togglePaused()
        control.togglePaused()
        assertEquals(false, publish().startedPaused)
        assertEquals(false, player.last())
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a pause during a reconnect outlasts it and never touches the dead session`() {
        for (dead in SessionState.entries.filterNot { it.hasStream }) {
            ui.value = ui.value.copy(paused = false)
            val lost = FakeSession(dead)
            published = lost
            control.togglePaused()
            assertTrue("$dead", ui.value.paused)
            assertEquals("$dead", emptyList<Boolean>(), lost.asked)
            assertEquals("$dead", true, publish().startedPaused)
        }
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `play during a reconnect does not start the frozen old stream`() {
        ui.value = ui.value.copy(paused = true)
        published = FakeSession(SessionState.FAILED)
        control.togglePaused()
        assertEquals("the player stays frozen until the next stream", emptyList<Boolean>(), player)
        assertEquals(false, publish().startedPaused)
        assertEquals(false, player.last())
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `the original file is paused and played without a relay`() {
        ui.value = ui.value.copy(directLocalFallback = true)
        control.togglePaused()
        control.togglePaused()
        assertEquals(listOf(true, false), player)
        assertTrue(control.ready)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `seeks are taken only while a stream is there to seek in`() {
        assertFalse("nothing published", control.ready)
        for (state in SessionState.entries) {
            published = FakeSession(state)
            val seekable = state in setOf(
                SessionState.BUFFERING, SessionState.SEEKING, SessionState.PLAYING, SessionState.PAUSED,
            )
            assertEquals("$state", seekable, control.ready)
        }
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `the last seek made without a stream is where the next one starts`() {
        ui.value = ui.value.copy(session = session(durationSeconds = 1_200.0), seekPreviewSeconds = 300.0)
        assertEquals("without a seek it goes on where it stopped", 60.0, control.nextStart(60.0), 0.0)

        control.seekLater(300.0)
        assertNull("the drag is over", ui.value.seekPreviewSeconds)
        assertEquals("the seek bar shows it", 300.0, ui.value.userPositionSeconds(), 0.0)
        control.seekLater(ui.value.userPositionSeconds() + 85.0)
        assertEquals(385.0, control.nextStart(60.0), 0.0)
        control.seekLater(-10.0)
        assertEquals("back to the start counts too", 0.0, control.nextStart(60.0), 0.0)
        control.seekLater(5_000.0)
        assertEquals("never past the end", 1_200.0, control.nextStart(60.0), 0.0)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a seek between two files does not reach the next one`() {
        ui.value = ui.value.copy(session = null, seekPreviewSeconds = 300.0)
        control.seekLater(300.0)
        assertNull(ui.value.seekPreviewSeconds)
        assertEquals(0.0, control.nextStart(0.0), 0.0)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `the next file plays after a paused one`() {
        control.pause()
        control.fileChangeBegins()
        assertFalse(control.pausedForNextFile())
        control.play()
        control.fileChangeBegins()
        assertFalse(control.pausedForNextFile())
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a pause made while the next file is looked up holds it, even if the last one was paused`() {
        control.fileChangeBegins()
        control.pause()
        assertTrue(control.pausedForNextFile())

        // Paused already: leaving the app during the next change asks again.
        control.fileChangeBegins()
        control.pause()
        assertTrue(control.pausedForNextFile())
        control.play()
        assertFalse("taken back", control.pausedForNextFile())
    }

    private fun session(durationSeconds: Double) = SessionInfo(
        sessionId = "s", mediaPort = 1, uplinkToken = null, downlinkToken = "t", downlinkCodec = "hevc",
        downlinkWidth = 1, downlinkHeight = 1, downlinkContainer = "matroska", epoch = 0,
        durationSeconds = durationSeconds, timeBase = null, averageRate = null, fitMode = "fit",
        resizeAlgorithm = null, model = "m", modelSkippedByBounds = false,
    )

    /** The next stream is ready: published, then started, as the view model does. */
    private fun publish() = FakeSession(SessionState.BUFFERING).also { session ->
        published = session
        control.start(session) { assertNull("loaded before it starts", session.startedPaused) }
    }

    private class FakeSession(initial: SessionState) : PlaybackSession {
        override val state = MutableStateFlow(initial)
        var startedPaused: Boolean? = null
        val asked = mutableListOf<Boolean>()

        override fun startServerPlayback(paused: Boolean) {
            check(state.value == SessionState.BUFFERING)
            startedPaused = paused
        }

        override fun setPaused(paused: Boolean) {
            check(state.value.hasStream)
            asked += paused
        }
    }
}
