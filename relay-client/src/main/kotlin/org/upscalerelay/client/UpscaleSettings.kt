package org.upscalerelay.client

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.upscalerelay.protocol.Capabilities
import org.upscalerelay.protocol.DisplaySize
import org.upscalerelay.protocol.DisplayTarget
import org.upscalerelay.protocol.HighBitDepth

/** How the user wants a video made, for a stream to play now and for a file to keep. */
data class UpscaleSettings(
    val display: DisplaySize,
    /** Null, or one the server does not have: the server's own choice ([ModelChoice]). */
    val model: String? = null,
    val qualityTier: String = "lossless-hevc",
    val fitMode: String = "fit",
    val resizeAlgorithm: String? = null,
    val highBitDepth: HighBitDepth? = null,
    val displayTarget: DisplayTarget? = null,
)

/**
 * [UpscaleSettings] as one server takes them: checked against what it
 * advertises, its model chosen and its deep colour settled. open_session and
 * `POST /downloads` carry the same fields, so a download is made exactly as
 * the stream would be.
 */
internal data class UpscaleRequest(
    val model: String,
    val display: DisplaySize,
    val qualityTier: String,
    val fitMode: String,
    val resizeAlgorithm: String?,
    val color: ColorRequest,
) {
    companion object {
        /** Throws [IllegalArgumentException] for a setting that this app or [caps] does not have. */
        fun of(settings: UpscaleSettings, caps: Capabilities): UpscaleRequest = with(settings) {
            require(qualityTier in RelaySessionController.ANDROID_HEVC_TIERS) {
                "Android does not support tier '$qualityTier'"
            }
            require(qualityTier in caps.qualityTiers) { "server does not support tier '$qualityTier'" }
            require(fitMode in RelaySessionController.FIT_MODES) { "unknown fit mode '$fitMode'" }
            require(resizeAlgorithm == null || resizeAlgorithm in caps.resizeAlgorithms) {
                "server does not support resize algorithm '$resizeAlgorithm'"
            }
            UpscaleRequest(
                model = ModelChoice.chosenModel(caps, model),
                display = display,
                qualityTier = qualityTier,
                fitMode = fitMode,
                resizeAlgorithm = resizeAlgorithm,
                color = ColorRequest.negotiate(caps, highBitDepth, displayTarget),
            )
        }
    }
}

/**
 * The fields themselves. The server maps only for a session that also asked
 * for deep colour (§3.5, §3.6), so a display is never sent alone.
 */
internal fun JsonObjectBuilder.putUpscaleRequest(request: UpscaleRequest) {
    put("model", request.model)
    put("quality_tier", request.qualityTier)
    put("display", buildJsonObject {
        put("w", request.display.width)
        put("h", request.display.height)
    })
    put("fit_mode", request.fitMode)
    if (!request.resizeAlgorithm.isNullOrBlank()) put("resize_algorithm", request.resizeAlgorithm)
    val depth = request.color.highBitDepth ?: return
    put("high_bit_depth", depth.wire)
    request.color.displayTarget?.let { put("display_target", it.toJson()) }
}

/** What `POST /downloads` asks for: the library's video at [path], made with [settings]. */
fun downloadRequest(path: String, settings: UpscaleSettings, caps: Capabilities): JsonObject = buildJsonObject {
    put("path", path)
    putUpscaleRequest(UpscaleRequest.of(settings, caps))
}
