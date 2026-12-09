package org.upscalerelay.client

import org.junit.Assert.assertEquals
import org.junit.Test
import org.upscalerelay.protocol.Capabilities
import org.upscalerelay.protocol.ModelInfo
import org.upscalerelay.protocol.VideoSize

class ModelChoiceTest {
    private fun server(vararg models: ModelInfo = arrayOf(
        ModelInfo(PASSTHROUGH_MODEL, 1),
        ModelInfo("2x_Model", 2),
        ModelInfo("SD_Anime_Defringe_Grain", 2, multi = true),
    )) = Capabilities(
        protocolVersion = 1,
        serverName = "test",
        models = models.toList(),
        qualityTiers = listOf("lossless-hevc"),
        qualityOptions = emptyList(),
        hasLibrary = true,
        resizeAlgorithms = emptyList(),
        defaultResizeAlgorithm = "lanczos",
    )

    @Test
    fun `a size needs both sides`() {
        assertEquals(VideoSize(3840, 2160), VideoSize.of(3840, 2160))
        assertEquals(null, VideoSize.of(3840, 0))
        assertEquals(null, VideoSize.of(null, 2160))
        assertEquals(null, VideoSize.of(-1, -1))
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `the chosen model is the requested one the server advertises, else its first upscaler`() {
        assertEquals("2x_Model", ModelChoice.chosenModel(server(), "2x_Model"))
        assertEquals("SD_Anime_Defringe_Grain", ModelChoice.chosenModel(server(), "SD_Anime_Defringe_Grain"))
        assertEquals("2x_Model", ModelChoice.chosenModel(server(), "gone"))
        assertEquals("2x_Model", ModelChoice.chosenModel(server(), null))
        assertEquals(PASSTHROUGH_MODEL, ModelChoice.chosenModel(server(), PASSTHROUGH_MODEL))
    }
}
