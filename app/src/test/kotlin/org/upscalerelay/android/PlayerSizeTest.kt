package org.upscalerelay.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.upscalerelay.protocol.DisplaySize

class PlayerSizeTest {
    private val full = DisplaySize(2960, 1848)
    private val floating = DisplaySize(1018, 573)
    private val half = DisplaySize(1470, 1848)
    private val picture = DisplaySize(2960, 1664)

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a video started in Picture-in-Picture is made for the player it came from`() {
        assertEquals(full, sizeToAskFor(full, floating, PlayerWindow.PICTURE_IN_PICTURE))
        assertEquals("beside another app the window counts", half, sizeToAskFor(full, half, PlayerWindow.MULTI_WINDOW))
        assertEquals(full, sizeToAskFor(half, full, PlayerWindow.FULL_SCREEN))
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `only a full screen player waits for landscape`() {
        fun settled(window: PlayerWindow, size: DisplaySize) =
            RelayUiState(playerWindow = window, display = size).playerSizeSettled
        assertFalse("about to turn", settled(PlayerWindow.FULL_SCREEN, DisplaySize(1848, 2960)))
        assertTrue(settled(PlayerWindow.FULL_SCREEN, full))
        assertTrue("a tall half never turns", settled(PlayerWindow.MULTI_WINDOW, half))
        assertTrue(settled(PlayerWindow.PICTURE_IN_PICTURE, half))
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a picture that would hardly grow is left alone`() {
        fun smaller(made: DisplaySize, now: DisplaySize, cover: Boolean = false) =
            clearlySmaller(made, now, picture, cover)
        assertTrue(smaller(made = half, now = full))
        assertFalse("shrunk", smaller(made = full, now = half))
        assertFalse("system bars", smaller(made = DisplaySize(2960, 1700), now = full))
        // The picture already had all the width there is: only its bars grow.
        assertFalse(smaller(made = DisplaySize(1470, 900), now = half))
        assertTrue("filling the screen, it is cut to the window's shape", smaller(DisplaySize(1470, 900), half, cover = true))
    }
}
