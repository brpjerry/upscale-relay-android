package org.upscalerelay.player.mpv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PausedPositionTest {
    private val position = PausedPosition()

    /** Paused with the picture on screen, then the app is left. */
    private fun pauseAndLeave(at: Double) {
        position.outputGone(at, at)
        position.paused(at, at)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a pause without a picture keeps its position while mpv moves on`() {
        pauseAndLeave(at = 4.0)
        assertEquals(4.0, position.orElse(14.0), 0.0)
        position.outputBack()
        assertEquals(4.0, position.orElse(40.0), 0.0)
        assertEquals(4.0, position.leftBehind(40.0)!!, 0.0)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `playing before mpv has said where the picture is goes back to the pause`() {
        pauseAndLeave(at = 4.0)
        position.outputBack()
        assertNull("nothing to do while paused", position.leftBehind(null))
        assertEquals(4.0, position.leftBehind(null, beforePlaying = true)!!, 0.0)
        assertNull("the picture is there", position.leftBehind(4.5, beforePlaying = true))
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `leaving again before the way back keeps the first position`() {
        pauseAndLeave(at = 4.0)
        position.outputBack()
        pauseAndLeave(at = 14.0)
        assertEquals(4.0, position.leftBehind(14.0)!!, 0.0)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a picture close to the pause needs no reload, and the position still holds`() {
        pauseAndLeave(at = 4.0)
        assertNull(position.leftBehind(5.5))
        assertNull(position.leftBehind(2.5))
        assertEquals(4.0, position.orElse(5.5), 0.0)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a pause after the picture went counts what was heard since, not mpv's jump`() {
        // Locking the screen with background playback off.
        position.outputGone(6.875, 6.8)
        position.paused(10.0, 8.2)
        assertEquals(8.275, position.orElse(10.0), 0.001)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `an audio delay is not mistaken for time heard`() {
        position.outputGone(100.0, 97.0)
        position.paused(104.0, 98.0)
        assertEquals(101.0, position.orElse(104.0), 0.001)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `playing and pausing in the background goes on from the first pause`() {
        pauseAndLeave(at = 4.0)
        position.played(audioSeconds = 4.0, hasOutput = false)
        assertEquals("mpv's position while it plays", 14.0, position.orElse(14.0), 0.0)
        position.paused(14.0, 9.0)
        assertEquals(9.0, position.orElse(14.0), 0.0)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `leaving before the first sound still counts what was heard`() {
        position.outputGone(0.0, 0.0)
        position.sought(20.0, paused = false, hasOutput = false)
        position.paused(26.0, 23.0)
        assertEquals(23.0, position.orElse(26.0), 0.0)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a video without sound falls back to mpv's position`() {
        position.outputGone(6.0, 0.0)
        position.paused(10.0, 0.0)
        assertEquals(10.0, position.orElse(12.0), 0.0)

        position.played(0.0, hasOutput = false)
        position.paused(40.0, 0.0)
        assertEquals(40.0, position.orElse(42.0), 0.0)

        position.sought(20.0, paused = false, hasOutput = false)
        position.paused(50.0, 0.0)
        assertEquals(50.0, position.orElse(52.0), 0.0)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `playing or seeking on screen, or a new stream, hands the position back to mpv`() {
        for (release in listOf<() -> Unit>(
            { position.played(4.0, hasOutput = true) },
            { position.sought(40.0, paused = true, hasOutput = true) },
            position::reset,
        )) {
            pauseAndLeave(at = 4.0)
            position.outputBack()
            release()
            assertEquals(40.0, position.orElse(40.0), 0.0)
            assertNull(position.leftBehind(40.0))
        }
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a seek from the notification while paused is the new pause`() {
        pauseAndLeave(at = 4.0)
        position.sought(20.0, paused = true, hasOutput = false)
        position.outputBack()
        assertEquals(20.0, position.orElse(24.0), 0.0)
        assertEquals(20.0, position.leftBehind(24.0)!!, 0.0)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a pause after a seek in the background counts what was heard since the seek`() {
        position.outputGone(4.0, 4.0)
        position.sought(20.0, paused = false, hasOutput = false)
        position.paused(26.0, 23.0)
        position.outputBack()
        assertEquals(23.0, position.orElse(26.0), 0.0)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `until the sound is heard again after a seek the target counts`() {
        val delay = 0.5
        position.outputGone(400.0, 400.0 - delay)
        position.sought(20.0, paused = false, hasOutput = false)
        position.paused(400.0, audioSeconds = 0.0)
        assertEquals(20.0, position.orElse(400.0), 0.0)

        position.sought(60.0, paused = true, hasOutput = false)
        position.played(audioSeconds = 0.0, hasOutput = false)
        position.paused(66.0, 63.0 - delay)
        assertEquals("three seconds heard since", 63.0, position.orElse(66.0), 0.001)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `leaving and returning while playing holds nothing`() {
        position.outputGone(4.0, 4.0)
        position.outputBack()
        position.paused(30.0, 30.0)
        assertEquals(30.0, position.orElse(30.0), 0.0)
        assertNull(position.leftBehind(40.0))
    }
}
