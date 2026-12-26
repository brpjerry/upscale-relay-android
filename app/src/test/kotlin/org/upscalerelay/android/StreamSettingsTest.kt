package org.upscalerelay.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.upscalerelay.client.PASSTHROUGH_MODEL
import org.upscalerelay.protocol.Capabilities
import org.upscalerelay.protocol.DisplaySize
import org.upscalerelay.protocol.DisplayTarget
import org.upscalerelay.protocol.ModelInfo
import org.upscalerelay.protocol.SessionInfo
import org.upscalerelay.protocol.VideoColor

class StreamSettingsTest {
    private val sdr = VideoColor(1, 1, 1)
    private val pq = VideoColor(9, 16, 9)

    private val capabilities = Capabilities(
        protocolVersion = 1, serverName = "test",
        models = listOf(PASSTHROUGH_MODEL, "2x_Model", "2x_Other").map { ModelInfo(it, null) },
        qualityTiers = emptyList(), qualityOptions = emptyList(), hasLibrary = true,
        resizeAlgorithms = emptyList(), defaultResizeAlgorithm = "lanczos", highBitDepth = true,
    )

    private fun session(
        model: String = "2x_Model",
        color: VideoColor = sdr,
        skippedByBounds: Boolean = false,
    ) = SessionInfo(
        sessionId = "s", mediaPort = 1, uplinkToken = null, downlinkToken = "t", downlinkCodec = "hevc",
        downlinkWidth = 1920, downlinkHeight = 1080, downlinkContainer = "matroska", epoch = 0, durationSeconds = null,
        timeBase = null, averageRate = null, fitMode = "fit", resizeAlgorithm = null,
        model = model, modelSkippedByBounds = skippedByBounds, downlinkColor = color,
    )

    /** The state a stream opened with [opened] plays in, the settings then changed by [change]. */
    private fun playing(
        session: SessionInfo = session(),
        opened: StreamSettings = settings(),
        change: StreamSettings.() -> StreamSettings = { this },
    ): RelayUiState {
        val now = opened.change()
        return RelayUiState(
            session = session, capabilities = capabilities, selectedModel = now.model,
            qualityTier = now.qualityTier, fitMode = now.fitMode, resizeAlgorithm = now.resizeAlgorithm,
            tenBitVideo = now.tenBitVideo, display = now.display,
        )
    }

    private fun settings(model: String = "2x_Model") = StreamSettings(
        model = model, qualityTier = "hevc-qp18", fitMode = "fit", resizeAlgorithm = "",
        tenBitVideo = false, display = DisplaySize(2960, 1848),
    )

    private fun RelayUiState.restarts(opened: StreamSettings?, decodesMain10: Boolean = true) =
        settingsRestartNeeded(opened, decodesMain10)

    @Test
    fun `a stream carrying the settings chosen now is left alone`() {
        val opened = settings()
        assertFalse(playing(opened = opened).restarts(opened))
        // Changed and changed back before the open published: nothing to do.
        assertFalse(playing(opened = opened) { copy(qualityTier = "hevc-qp4").copy(qualityTier = "hevc-qp18") }.restarts(opened))
    }

    @Test
    fun `no stream known to carry settings always restarts`() {
        // A restart, reconnect or advance took the stream down and has not
        // published another: a settings restart that was cancelled, or one
        // that failed.
        assertTrue(playing().restarts(opened = null))
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `model, quality, framing and resize changes always restart`() {
        val opened = settings()
        assertTrue(playing(opened = opened) { copy(model = "2x_Other") }.restarts(opened))
        assertTrue(playing(session(skippedByBounds = true), opened) { copy(model = "2x_Other") }.restarts(opened))
        assertTrue(playing(opened = opened) { copy(qualityTier = "hevc-qp4") }.restarts(opened))
        assertTrue(playing(opened = opened) { copy(fitMode = "fill") }.restarts(opened))
        assertTrue(playing(opened = opened) { copy(resizeAlgorithm = "bicubic") }.restarts(opened))
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a stream made for half the screen is too small once the player has all of it`() {
        val opened = settings().copy(display = DisplaySize(1470, 1848))
        assertFalse("still in that half", playing(opened = opened).playerOutgrew(opened))
        val enlarged = playing(opened = opened) { copy(display = DisplaySize(2960, 1848)) }
        assertTrue(enlarged.playerOutgrew(opened))
        assertFalse("a size is no setting", enlarged.restarts(opened))
        val full = settings()
        assertFalse("smaller again", playing(opened = full) { copy(display = opened.display) }.playerOutgrew(full))
    }

    @Test
    fun `the 10-bit switch restarts only an SDR stream it changes`() {
        val opened = settings()
        assertTrue(playing(opened = opened) { copy(tenBitVideo = true) }.restarts(opened))
        assertFalse(playing(session(color = pq), opened) { copy(tenBitVideo = true) }.restarts(opened))
        assertFalse(playing(opened = opened) { copy(tenBitVideo = true) }.restarts(opened, decodesMain10 = false))
    }

    @Test
    fun `a model chosen while an open ran survives its publish and restarts it`() {
        // The open read 2x_Model; the user picked 2x_Other before it published.
        val read = settings()
        val published = read.carrying(chosenModel = "2x_Model", qualityTier = "hevc-qp18")
        val selection = settledChoice(current = "2x_Other", read = read.model, resolved = published.model)
        assertEquals("2x_Other", selection)
        assertTrue(playing(opened = published) { copy(model = selection) }.restarts(published))
    }

    @Test
    fun `an unadvertised choice settles on the server's model without a restart`() {
        // Chosen on another server; this one opened its own first model.
        val read = settings(model = "2x_Gone")
        val published = read.carrying(chosenModel = "2x_Model", qualityTier = "hevc-qp4")
        assertEquals("2x_Model", settledChoice(current = "2x_Gone", read = "2x_Gone", resolved = "2x_Model"))
        assertEquals("hevc-qp4", settledChoice(current = "hevc-qp18", read = "hevc-qp18", resolved = "hevc-qp4"))
        assertFalse(playing(opened = published) { copy(model = "2x_Model", qualityTier = "hevc-qp4") }.restarts(published))
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a download is made for the whole screen at its best, whatever the app is in right now`() {
        val screen = DisplaySize(2960, 1848)
        val now = RelayUiState(
            display = DisplaySize(1000, 1848),
            fullScreen = screen,
            playerWindow = PlayerWindow.MULTI_WINDOW,
            displayHdr = DisplayHdr(hdr = true, peakNits = 540.0),
            powerSave = true,
        )
        assertEquals(TargetScreen(screen, DisplayTarget("pq", 540.0)), now.downloadScreen(sdkInt = 36))
        assertEquals("the setting does count", DisplayTarget.SDR, now.copy(hdrOutput = false).downloadScreen(36).target)
        assertEquals("nor can Android 12 show it", DisplayTarget.SDR, now.downloadScreen(sdkInt = 32).target)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a download asked for before any player was laid out is made for the screen, never for a guess`() {
        val fresh = RelayUiState(fullScreen = fullScreenSize(1080, 2340))
        assertEquals(DisplaySize(2340, 1080), fresh.downloadScreen(sdkInt = 36).size)
        assertNull("no screen", fullScreenSize(0, 0))
        assertThrows(IllegalStateException::class.java) { RelayUiState().downloadScreen(sdkInt = 36) }
    }
}
