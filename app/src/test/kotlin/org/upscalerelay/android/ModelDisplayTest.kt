package org.upscalerelay.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.upscalerelay.client.PASSTHROUGH_MODEL
import org.upscalerelay.client.PlaybackEndpoint
import org.upscalerelay.protocol.ModelInfo
import org.upscalerelay.protocol.SessionInfo

class ModelDisplayTest {
    private fun session(model: String, skippedByBounds: Boolean = false) = SessionInfo(
        sessionId = "s", mediaPort = 1, uplinkToken = null, downlinkToken = "t", downlinkCodec = "hevc",
        downlinkWidth = 1, downlinkHeight = 1, downlinkContainer = "matroska", epoch = 0, durationSeconds = null,
        timeBase = null, averageRate = null, fitMode = "fit", resizeAlgorithm = null,
        model = model, modelSkippedByBounds = skippedByBounds,
    )

    private fun endpoint(model: String, skippedByBounds: Boolean = false) = PlaybackEndpoint(
        localUrl = "http://127.0.0.1:1/", originalMediaUrl = null, originalMediaCredential = null,
        subtitleFontsDirectory = null,
        auxTracks = "external", auxAttachments = "embedded", requestedAuxTracks = null,
        requestedAuxAttachments = null, session = session(model, skippedByBounds), model = model,
        qualityTier = "lossless-hevc", fitMode = "fit", resizeAlgorithm = null,
    )

    // Bugs caught: 0, False positives: 0
    @Test
    fun `the player says when the server skipped the model above max resolution`() {
        assertEquals(
            "passthrough (above max resolution)",
            endpoint("2x_Model", skippedByBounds = true).modelDescription(),
        )
        assertEquals(
            "passthrough (above max resolution)",
            endpoint("SD_Anime_Defringe_Grain", skippedByBounds = true).modelDescription(),
        )
        assertEquals(
            PASSTHROUGH_MODEL,
            endpoint(PASSTHROUGH_MODEL, skippedByBounds = true).modelDescription(),
        )
        assertEquals(
            PASSTHROUGH_MODEL,
            endpoint(PASSTHROUGH_MODEL, skippedByBounds = false).modelDescription(),
        )
        assertEquals("2x_Model", endpoint("2x_Model", skippedByBounds = false).modelDescription())
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `model supporting labels tag multi-model presets alongside scale factor`() {
        assertEquals("Preset · ×2", ModelInfo("SD_Anime_Defringe_Grain", 2, multi = true).supportingLabel())
        assertEquals("Preset", ModelInfo("SD_Restore", null, multi = true).supportingLabel())
        assertEquals("×2", ModelInfo("2x_Model", 2, multi = false).supportingLabel())
        assertNull(ModelInfo("Auto", null, multi = false, auto = true).supportingLabel())
        assertNull(ModelInfo("passthrough", null, multi = false).supportingLabel())
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `Auto model description stays plain Auto unless skipped by preset bounds`() {
        assertEquals("Auto", endpoint("Auto", skippedByBounds = false).modelDescription())
        assertEquals(
            "passthrough (above max resolution)",
            endpoint("Auto", skippedByBounds = true).modelDescription(),
        )
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `the rebuffer warning treats bounds-skipped sessions like passthrough`() {
        assertEquals(
            "The server is not keeping up with passthrough at hevc-qp4. A lower quality should play smoothly.",
            sustainWarning(PASSTHROUGH_MODEL, "hevc-qp4"),
        )
        assertEquals(
            "The server is not keeping up with passthrough at hevc-qp4. A lower quality should play smoothly.",
            sustainWarning("2x_Model", "hevc-qp4", modelSkippedByBounds = true),
        )
        assertEquals(
            "The server is not keeping up with passthrough at hevc-qp4. A lower quality should play smoothly.",
            sustainWarning("Auto", "hevc-qp4", modelSkippedByBounds = true, isAutoModel = true),
        )
        assertEquals(
            "The server is not keeping up with Auto at hevc-qp4. A lower quality or another model may play smoothly.",
            sustainWarning("Auto", "hevc-qp4", modelSkippedByBounds = false, isAutoModel = true),
        )
        assertEquals(
            "The server is not keeping up with 2x_Model at hevc-qp4. A smaller model or lower quality should play smoothly.",
            sustainWarning("2x_Model", "hevc-qp4", modelSkippedByBounds = false),
        )
    }
}
