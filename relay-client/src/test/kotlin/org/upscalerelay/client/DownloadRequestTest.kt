package org.upscalerelay.client

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.upscalerelay.protocol.Capabilities
import org.upscalerelay.protocol.DisplaySize
import org.upscalerelay.protocol.DisplayTarget
import org.upscalerelay.protocol.HighBitDepth

/** A download is made with the settings a stream would be opened with. */
class DownloadRequestTest {
    private val hdr = Capabilities.fromJson(
        json(
            """{"protocol_version":1,"server_name":"s","models":[{"name":"Auto","auto":true},{"name":"Anime"}],
            "quality_tiers":["lossless-hevc","hevc-qp4"],"resize_algorithms":["lanczos","spline36"],
            "high_bit_depth":true,"display_mapping":true}""",
        ),
    )
    private val settings = UpscaleSettings(
        display = DisplaySize(2960, 1848),
        model = "Anime",
        qualityTier = "hevc-qp4",
        fitMode = "cover",
        resizeAlgorithm = "spline36",
        highBitDepth = HighBitDepth.HDR,
        displayTarget = DisplayTarget("pq", 540.0),
    )

    // Bugs caught: 0, False positives: 0
    @Test
    fun `it carries every setting of an open and nothing of a session`() {
        val request = downloadRequest("Shows/One.mkv", settings, hdr)
        assertEquals(
            json(
                """{"path":"Shows/One.mkv","model":"Anime","quality_tier":"hevc-qp4","display":{"w":2960,"h":1848},
                "fit_mode":"cover","resize_algorithm":"spline36","high_bit_depth":"hdr",
                "display_target":{"transfer":"pq","peak_nits":540.0}}""",
            ),
            request,
        )
        val open = serverFileOpenMessage(
            "Shows/One.mkv", UpscaleRequest.of(settings, hdr),
            requestMuxedAuxTracks = true, requestCachedAttachments = true,
        )
        assertEquals(request - "path", open.filterKeys { it in request && it != "path" })
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `it is limited to what the server has`() {
        val plain = hdr.copy(highBitDepth = false, displayMapping = false)
        val request = downloadRequest("One.mkv", settings.copy(model = "Gone"), plain)
        assertEquals("\"Auto\"", request["model"].toString())
        assertEquals(emptySet<String>(), request.keys intersect setOf("high_bit_depth", "display_target"))
        assertThrows(IllegalArgumentException::class.java) {
            downloadRequest("One.mkv", settings.copy(qualityTier = "hevc-qp18"), plain)
        }
    }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
}
