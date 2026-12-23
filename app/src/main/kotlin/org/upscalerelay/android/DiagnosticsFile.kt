package org.upscalerelay.android

import java.io.File
import java.io.IOException

/**
 * The telemetry snapshot adb reads, replaced every second of playback. A write
 * that fails costs that snapshot and nothing else, since the loop writing it
 * also saves progress and runs the watchdogs. [onFailure] hears of the first
 * failure since a write last worked.
 */
internal class DiagnosticsFile(
    private val file: File,
    private val onFailure: (IOException) -> Unit,
) {
    private var failing = false

    fun write(text: String) {
        try {
            file.writeText(text)
            failing = false
        } catch (error: IOException) {
            if (!failing) onFailure(error)
            failing = true
        }
    }
}
