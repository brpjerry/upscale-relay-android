package org.upscalerelay.android

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioFocusTest {
    private var granted = true
    private var requests = 0
    private var abandoned = 0
    private var paused = false
    private var mayResume = true
    private val focus: AudioFocus = AudioFocus(
        request = {
            requests++
            granted
        },
        abandon = { abandoned++ },
        playing = { !paused },
        mayResume = { mayResume },
        setPaused = ::press,
    )

    /** As the view model does it: play needs the focus, and any press is the latest wish. */
    private fun press(pause: Boolean) {
        focus.keepAsIs()
        if (pause || focus.take()) paused = pause
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `playing on takes the focus once`() {
        assertTrue(focus.take())
        assertTrue(focus.take())
        assertEquals(1, requests)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `after another app took over for good, play asks again and the next interruption pauses again`() {
        focus.take()
        repeat(2) { round ->
            focus.changed(AudioManager.AUDIOFOCUS_LOSS)
            assertTrue("paused", paused)
            assertEquals("the lost request is given up", round + 1, abandoned)
            press(pause = false)
            assertFalse("plays", paused)
            assertEquals("asked again", round + 2, requests)
        }
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `play stays paused while the system refuses the sound`() {
        press(pause = true)
        granted = false
        press(pause = false)
        assertTrue(paused)
        granted = true
        press(pause = false)
        assertFalse(paused)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a video refused the sound during an interruption does not start when that ends`() {
        focus.take()
        focus.changed(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        // The next video would play, asks before it loads, and starts paused.
        granted = false
        assertFalse(focus.take())
        focus.changed(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(paused)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a short interruption pauses and ends by playing on`() {
        focus.take()
        focus.changed(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertTrue(paused)
        focus.changed(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(paused)
        assertEquals("the system gave it back", 1, requests)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `play during a short interruption takes the sound back`() {
        focus.take()
        focus.changed(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        press(pause = false)
        assertFalse(paused)
        assertEquals(2, requests)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `the focus coming back never undoes a pause, nor one made meanwhile`() {
        focus.take()
        press(pause = true)
        focus.changed(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        focus.changed(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue("paused before the interruption", paused)

        press(pause = false)
        focus.changed(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        press(pause = true)
        focus.changed(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue("paused during it", paused)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `an interruption that turns out to be for good, or a closed video, plays nothing later`() {
        for (end in listOf<() -> Unit>({ focus.changed(AudioManager.AUDIOFOCUS_LOSS) }, focus::release)) {
            press(pause = false)
            focus.changed(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            end()
            focus.changed(AudioManager.AUDIOFOCUS_GAIN)
            assertTrue(paused)
            focus.release()
            val before = requests
            press(pause = false)
            assertEquals("the next start asks again", before + 1, requests)
        }
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `the focus coming back starts nothing where the app may not play`() {
        focus.take()
        focus.changed(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        mayResume = false
        focus.changed(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(paused)
        mayResume = true
        focus.changed(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue("nor later", paused)
    }
}
