package org.upscalerelay.android

import android.media.AudioManager

/**
 * The player's claim to the sound, which only one app has at a time. Every
 * start of playback makes sure of it ([take]), as another app may have taken
 * it since the last one.
 */
internal class AudioFocus(
    /** Asks the system for the focus; false if it refuses. */
    private val request: () -> Boolean,
    private val abandon: () -> Unit,
    private val playing: () -> Boolean,
    /** Whether the app may start playing by itself as things stand. */
    private val mayResume: () -> Boolean,
    private val setPaused: (Boolean) -> Unit,
) {
    private var held = false
    private var resumeOnGain = false

    /**
     * Whether the player may make a sound now. After a refusal the user has
     * to press play again: whatever an interruption paused before is not to
     * start by itself any more.
     */
    fun take(): Boolean {
        if (!held) held = request()
        if (!held) resumeOnGain = false
        return held
    }

    /** Playback is over. */
    fun release() {
        abandon()
        held = false
        resumeOnGain = false
    }

    /** Somebody pressed play or pause: getting the focus back must not undo it. */
    fun keepAsIs() {
        resumeOnGain = false
    }

    /** [AudioManager.OnAudioFocusChangeListener] */
    fun changed(change: Int) {
        when (change) {
            // For good, and the system never gives it back: without a new
            // request, playing on would mix with the other app's sound.
            AudioManager.AUDIOFOCUS_LOSS -> {
                release()
                setPaused(true)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
            -> {
                held = false
                if (playing()) {
                    setPaused(true)
                    resumeOnGain = true
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                held = true
                val resume = resumeOnGain && mayResume()
                resumeOnGain = false
                if (resume) setPaused(false)
            }
        }
    }
}
