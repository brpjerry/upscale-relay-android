package org.upscalerelay.player.mpv

import kotlin.math.abs

/**
 * Where a video paused without a picture stays.
 *
 * Leaving the app or locking the screen takes mpv's video output away, and
 * coming back gives it a new one. Each time mpv has to restart its decoder at
 * a complete picture, and as a relay stream cannot be read back, it takes a
 * later one and reports that as the position, seconds ahead. The user moved
 * nothing, so the position they paused at counts until they play or seek.
 *
 * The output often goes first and the pause comes a moment later, or much
 * later from the notification. mpv's position is wrong by then, so the pause
 * counts from the last picture and what was heard since.
 *
 * Guarded by the engine's lock.
 */
internal class PausedPosition {
    /** [audioSeconds] is null without sound, or before the first of it. */
    private class Moment(val positionSeconds: Double, val audioSeconds: Double?)

    /** When mpv's position was last right, while it has no output. */
    private var lastRight: Moment? = null
    private var held: Double? = null

    /** mpv's output goes, playing or paused. */
    fun outputGone(positionSeconds: Double, audioSeconds: Double) {
        if (lastRight == null) lastRight = Moment(positionSeconds, audioSeconds.takeIf { it > 0.0 })
    }

    /** mpv has an output again. A pause keeps its position; playing, mpv's counts. */
    fun outputBack() {
        if (held == null) lastRight = null
    }

    /** [audioSeconds] is zero until something is heard after a seek, and without sound. */
    fun paused(positionSeconds: Double, audioSeconds: Double) {
        val from = lastRight ?: return
        if (held != null) return
        held = when {
            // The sound's own position is off by an audio delay at most.
            // Without sound there is nothing better than mpv's.
            from.audioSeconds == null -> audioSeconds.takeIf { it > 0.0 } ?: positionSeconds
            audioSeconds <= 0.0 -> from.positionSeconds
            else -> from.positionSeconds + (audioSeconds - from.audioSeconds).coerceAtLeast(0.0)
        }
    }

    /** Playing on. Without an output ([hasOutput]), a later pause counts from here. */
    fun played(audioSeconds: Double, hasOutput: Boolean) {
        if (hasOutput) {
            reset()
        } else {
            held?.let { lastRight = Moment(it, if (audioSeconds > 0.0) audioSeconds else lastRight?.audioSeconds) }
        }
        held = null
    }

    /**
     * A seek within the stream: mpv's position counts again. Without an
     * output the next one still moves it, so [targetSeconds] is where the
     * video is paused, or plays on from.
     */
    fun sought(targetSeconds: Double, paused: Boolean, hasOutput: Boolean) {
        val from = lastRight
        reset()
        if (hasOutput) return
        // The sound keeps its distance from the picture (an audio delay).
        val audio = from?.audioSeconds?.let { targetSeconds + it - from.positionSeconds }
        lastRight = Moment(targetSeconds, audio)
        if (paused) held = targetSeconds
    }

    /** A new stream: mpv's position counts again. */
    fun reset() {
        lastRight = null
        held = null
    }

    /** The position to report while mpv says [positionSeconds]. */
    fun orElse(positionSeconds: Double): Double = held ?: positionSeconds

    /**
     * Where to go back to if mpv moved while paused; else null. It is at
     * [positionSeconds], or on its way somewhere with null, which can wait
     * unless the user is about to play ([beforePlaying]): playing on from
     * wherever the picture turns up would skip what lies between.
     */
    fun leftBehind(positionSeconds: Double?, beforePlaying: Boolean = false): Double? = held?.takeIf {
        if (positionSeconds == null) beforePlaying else abs(positionSeconds - it) > TOLERANCE_SECONDS
    }

    private companion object {
        /** Less is a picture or two away and not worth a reload. */
        const val TOLERANCE_SECONDS = 2.0
    }
}
