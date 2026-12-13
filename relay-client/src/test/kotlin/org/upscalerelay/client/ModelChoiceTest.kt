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

    // Bugs caught: 0, False positives: 0
    @Test
    fun `Auto wins for fresh or missing choices while keeping saved models and falling back if Auto disappears`() {
        val withAuto = server(
            ModelInfo("Auto", null, auto = true),
            ModelInfo("2x_Model", 2),
            ModelInfo("SD_Anime_Defringe_Grain", 2, multi = true),
            ModelInfo(PASSTHROUGH_MODEL, 1),
        )
        assertEquals("Auto", ModelChoice.chosenModel(withAuto, null))
        assertEquals("Auto", ModelChoice.chosenModel(withAuto, "gone"))
        assertEquals("Auto", ModelChoice.chosenModel(withAuto, "Auto"))
        // Existing users keep their saved model rather than being moved to Auto.
        assertEquals("2x_Model", ModelChoice.chosenModel(withAuto, "2x_Model"))
        assertEquals(PASSTHROUGH_MODEL, ModelChoice.chosenModel(withAuto, PASSTHROUGH_MODEL))

        // If Auto disappears from the server, saved Auto falls back to the first real model.
        val withoutAuto = server(
            ModelInfo("2x_Model", 2),
            ModelInfo(PASSTHROUGH_MODEL, 1),
        )
        assertEquals("2x_Model", ModelChoice.chosenModel(withoutAuto, "Auto"))
    }
}
