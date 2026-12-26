package org.upscalerelay.android

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.upscalerelay.client.Download
import org.upscalerelay.client.DownloadState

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
    fun `a closed download is no longer the one playing, and one opened meanwhile is`() {
        val download = Download(
            id = "1", host = "192.0.2.5", port = 8590, path = "one.mkv", request = JsonObject(emptyMap()),
            requestId = "r", historyKey = "k", name = "one.mkv", state = DownloadState.DONE, file = "/one.mkv",
        )
        val playingIt = playing.copy(playingDownload = download)
        assertNull(playingIt.closed(newerOpen = false).playingDownload)
        assertEquals(download, playingIt.closed(newerOpen = true).playingDownload)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a new open that already gave up does not leave the overlay up`() {
        assertFalse(playing.copy(busy = false).closed(newerOpen = true).busy)
    }
}
