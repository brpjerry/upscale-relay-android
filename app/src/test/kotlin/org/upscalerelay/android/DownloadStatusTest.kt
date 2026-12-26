package org.upscalerelay.android

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.upscalerelay.client.Download
import org.upscalerelay.client.DownloadState
import org.upscalerelay.protocol.VideoColor

class DownloadStatusTest {
    private fun download(
        path: String,
        state: DownloadState = DownloadState.DONE,
        server: String = "id:a",
        host: String = "192.0.2.5",
    ) = Download(
        id = "$server/$path",
        host = host,
        port = 8590,
        path = path,
        request = JsonObject(mapOf("model" to JsonPrimitive("Auto"), "quality_tier" to JsonPrimitive("hevc-qp10"))),
        requestId = "r",
        historyKey = serverHistoryKey(server, path),
        name = path.substringAfterLast('/'),
        state = state,
    )

    // Bugs caught: 0, False positives: 0
    @Test
    fun `each state says how far it is, what it waits for, or what became of it`() {
        val moving = download("a.mkv", DownloadState.DOWNLOADING).copy(progress = 0.426, secondsLeft = 754.0)
        assertEquals("Upscaling and downloading · 42% · 13 min left", moving.statusLine())
        assertEquals("not done before it is", "Upscaling and downloading · 99%", moving.copy(progress = 1.0, secondsLeft = null).statusLine())
        assertEquals("Building the engine · 42%", moving.copy(note = "Building the engine", secondsLeft = null).statusLine())
        assertEquals(
            "The server cannot be reached.",
            download("a.mkv", DownloadState.WAITING).copy(note = "The server cannot be reached.", progress = 0.4).statusLine(),
        )
        assertEquals("No space.", download("a.mkv", DownloadState.FAILED).copy(error = "No space.").statusLine())
        val done = download("a.mkv").copy(width = 3840, height = 2160, size = 36_000_000_000, color = VideoColor(9, 16, 9))
        assertEquals("3840×2160 · HDR · Auto · hevc-qp10 · ${"%.1f".format(36.0)} GB", done.statusLine())
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `the notification follows the download that moves and counts the others`() {
        val waiting = download("a.mkv", DownloadState.WAITING)
        val moving = download("b.mkv", DownloadState.DOWNLOADING).copy(progress = 0.5)
        val others = listOf(download("c.mkv"), download("d.mkv", DownloadState.FAILED))
        assertEquals(
            DownloadNotice("b and 1 more", "Upscaling and downloading · 50%", 0.5),
            downloadNotice(listOf(waiting, moving) + others),
        )
        assertEquals(DownloadNotice("a", "Waiting for its turn", null), downloadNotice(others + waiting))
        assertNull(downloadNotice(others))
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `the video before and after come from the same folder of the same server`() {
        val current = download("Show/02.mkv")
        val first = download("Show/01.mkv")
        // The server had another address when this one was made.
        val fourth = download("Show/04.mkv", host = "192.0.2.6")
        val list = listOf(
            fourth, current, first,
            download("Show/03.mkv", DownloadState.DOWNLOADING),
            download("Show/02b.mkv", server = "id:b"),
            download("Other/03.mkv"),
        )
        assertEquals(fourth, nextDownload(list, current) { false })
        assertNull("what was watched is skipped", nextDownload(list, current) { it == fourth })
        assertEquals(first, previousDownload(list, current))
        assertNull(previousDownload(list, first))
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `unfinished downloads are listed first, in their order, then the newest finished one`() {
        val states = listOf(DownloadState.DONE, DownloadState.FAILED, DownloadState.DONE, DownloadState.WAITING)
        val list = states.mapIndexed { index, state -> download("$index.mkv", state) }
        assertEquals(listOf("1.mkv", "3.mkv", "2.mkv", "0.mkv"), downloadsInScreenOrder(list).map { it.name })
    }
}
