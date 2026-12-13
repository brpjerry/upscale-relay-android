package org.upscalerelay.android

import org.upscalerelay.client.PASSTHROUGH_MODEL
import org.upscalerelay.client.PlaybackEndpoint
import org.upscalerelay.protocol.ModelInfo

/*
 * How models, multi-model presets, and server-side resolution-bound skips
 * appear in the player UI and sustain warnings.
 */

/**
 * The model a session was opened with, as the player names it:
 * "passthrough (above max resolution)" when the server skipped every stage
 * of the selected model/preset due to manifest max_height / max_width.
 */
internal fun PlaybackEndpoint.modelDescription(): String =
    if (session.modelSkippedByBounds && model != PASSTHROUGH_MODEL) {
        "$PASSTHROUGH_MODEL (above max resolution)"
    } else {
        model
    }

/**
 * Trailing label for a model row in the Settings model list and the player's
 * Model sheet (e.g. "Preset · ×2", "Preset", or "×2").
 */
internal fun ModelInfo.supportingLabel(): String? {
    val parts = buildList {
        if (multi) add("Preset")
        scaleFactor?.let { add("×$it") }
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/**
 * The warning after repeated rebuffers, naming the model the session really
 * runs: when passthrough ran (either chosen directly or because the server
 * skipped every stage due to bounds), another model changes nothing, so only
 * the quality is worth lowering. For the server's Auto virtual model, the user
 * cannot pick a smaller chain inside Auto (and Auto may already have resolved
 * to passthrough), so put lower quality first and suggest trying another model.
 */
internal fun sustainWarning(
    sessionModel: String,
    qualityTier: String,
    modelSkippedByBounds: Boolean = false,
    isAutoModel: Boolean = false,
): String {
    val effectivePassthrough = sessionModel == PASSTHROUGH_MODEL || modelSkippedByBounds
    val label = if (effectivePassthrough) PASSTHROUGH_MODEL else sessionModel
    return "The server is not keeping up with $label at $qualityTier. " + when {
        effectivePassthrough -> "A lower quality should play smoothly."
        isAutoModel -> "A lower quality or another model may play smoothly."
        else -> "A smaller model or lower quality should play smoothly."
    }
}
