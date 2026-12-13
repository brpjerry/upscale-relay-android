package org.upscalerelay.client

import org.upscalerelay.protocol.Capabilities

/** The server's model that streams the source without upscaling it. */
const val PASSTHROUGH_MODEL = "passthrough"

/**
 * Resolves the model a session opens with. The client always sends the user's
 * chosen model; per-model and per-stage resolution bounds (`max_height` /
 * `max_width`) are enforced server-side.
 */
object ModelChoice {
    /**
     * [requested] when the server advertises it, else [Capabilities.phaseOneModel]
     * (preferring the server's Auto entry when advertised, then the first single
     * non-passthrough model, then the first multi-model preset, then [PASSTHROUGH_MODEL]).
     */
    fun chosenModel(caps: Capabilities, requested: String?): String =
        requested?.takeIf { name -> caps.models.any { it.name == name } } ?: caps.phaseOneModel
}
