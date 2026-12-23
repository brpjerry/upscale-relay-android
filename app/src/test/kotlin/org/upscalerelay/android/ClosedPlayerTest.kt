package org.upscalerelay.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClosedPlayerTest {
    private val playing = RelayUiState(
        busy = true,
        playingPath = "one.mkv",
        paused = true,
        seekTargetSeconds = 40.0,
        directLocalFallback = true,
    )

    // Bugs caught: 0, False positives: 0
    @Test
    fun `closing alone leaves the library usable`() {
        val closed = playing.closed(newerOpen = false)
        assertFalse(closed.busy)
        assertNull(closed.playingPath)
        assertFalse(closed.paused)
        assertNull(closed.seekTargetSeconds)
        assertFalse(closed.directLocalFallback)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a video opened meanwhile keeps its file, its pause and the loading overlay`() {
        val closed = playing.copy(playingPath = "two.mkv").closed(newerOpen = true)
        assertTrue(closed.busy)
        assertEquals("two.mkv", closed.playingPath)
        assertTrue(closed.paused)
        assertFalse("the closed video's mode", closed.directLocalFallback)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a new open that already gave up does not leave the overlay up`() {
        assertFalse(playing.copy(busy = false).closed(newerOpen = true).busy)
    }
}
