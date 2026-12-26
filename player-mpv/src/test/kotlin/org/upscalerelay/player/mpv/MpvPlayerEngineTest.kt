package org.upscalerelay.player.mpv

import org.junit.Assert.assertEquals
import org.junit.Test

class MpvPlayerEngineTest {
    private val hdrPicture = MpvMetrics(
        hardwareDecoder = "mediacodec",
        videoPixelFormat = "mediacodec",
        videoHwPixelFormat = "p010",
        videoGamma = "pq",
        videoPrimaries = "bt.2020",
        videoSignalPeak = 49.26,
    )

    @Test
    fun `a video param mpv reports unavailable is cleared alone`() {
        assertEquals(hdrPicture.copy(videoHwPixelFormat = ""), hdrPicture.withoutVideoParam("video-params/hw-pixelformat"))
        assertEquals(hdrPicture.copy(videoGamma = ""), hdrPicture.withoutVideoParam("video-params/gamma"))
        assertEquals(hdrPicture.copy(videoSignalPeak = 0.0), hdrPicture.withoutVideoParam("video-params/sig-peak"))
        // Other properties keep what they had: only the picture's description is per-frame.
        assertEquals(hdrPicture, hdrPicture.withoutVideoParam("hwdec-current"))
        assertEquals(hdrPicture, hdrPicture.withoutVideoParam("video-params/w"))
    }

    @Test
    fun `a new stream starts with no picture description but keeps its decoder`() {
        assertEquals(MpvMetrics(hardwareDecoder = "mediacodec"), hdrPicture.withoutVideoParams())
    }

    @Test
    fun `relay load tolerates an indefinitely silent loopback stream`() {
        assertEquals("network-timeout=0,pause=yes", relayLoadOptions())
    }

    @Test
    fun `relay load does not attach the original media up front`() {
        // Attaching here would leave mpv's external demuxers at the start of
        // the original file rather than at the epoch's position.
        assertEquals(false, relayLoadOptions().contains("audio-file"))
        assertEquals(false, relayLoadOptions().contains("sub-files"))
    }

    @Test
    fun `relay load holds the epoch paused until its audio is attached`() {
        // Without this the picture runs on alone while the attach completes
        // and mpv reconciles the drift by dropping frames on every start.
        assertEquals(true, relayLoadOptions().contains("pause=yes"))
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a file loaded again keeps the tracks chosen for it`() {
        assertEquals("start=12.5,pause=no", directLoadOptions(12.5, paused = false))
        assertEquals(
            "start=0.0,pause=yes,aid=2,sid=no",
            directLoadOptions(0.0, paused = true, audio = TrackChoice(2), subtitle = TrackChoice(null)),
        )
    }

    @Test
    fun `forwarded mpv log lines have media URLs redacted`() {
        assertEquals(
            "Failed to open <url>",
            MpvPlayerEngine.redactUrls("Failed to open http://server:8590/media/Shows/Secret%20Episode.mkv"),
        )
        assertEquals(
            "stream <url> ended, audio <url>",
            MpvPlayerEngine.redactUrls(
                "stream tcp://127.0.0.1:40123 ended, audio http://127.0.0.1:8123/doc",
            ),
        )
        assertEquals("no urls here 10/20", MpvPlayerEngine.redactUrls("no urls here 10/20"))
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `forwarded mpv log lines have bearer tokens redacted`() {
        assertEquals(
            "http: header 'Authorization: Bearer <hidden>",
            MpvPlayerEngine.redactSecrets("http: header 'Authorization: Bearer abc.DEF-1,2'"),
        )
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `original media gets the header it was given and never the last one's`() {
        fun commands(authorization: String?) = httpHeaderCommands(authorization).map { it.toList() }
        val clear = listOf("change-list", "http-header-fields", "clr", "")
        assertEquals(listOf(clear), commands(null))
        assertEquals(
            listOf(clear, listOf("change-list", "http-header-fields", "append", "Authorization: Bearer a,b")),
            commands("Bearer a,b"),
        )
        val load = RelayLoad("tcp://", ExternalMedia("http://", "Bearer a,b"), null, RelayAuxMode.EXTERNAL)
        assertEquals(false, "a,b" in load.toString())
    }

    @Test
    fun `track choices remap by descriptor and occurrence instead of numeric id`() {
        val original = listOf(
            track(2, MpvTrack.Type.AUDIO, "jpn", "Main", "aac"),
            track(3, MpvTrack.Type.AUDIO, "jpn", "Main", "aac"),
        )
        val remembered = rememberTrack(original, MpvTrack.Type.AUDIO, 3)
        val reloaded = listOf(
            track(9, MpvTrack.Type.AUDIO, "jpn", "Main", "aac"),
            track(10, MpvTrack.Type.AUDIO, "jpn", "Main", "aac"),
        )
        assertEquals(10, remapTrack(reloaded, remembered))
    }

    @Test
    fun `numeric id is reused only while its descriptor still matches`() {
        val remembered = rememberTrack(
            listOf(track(2, MpvTrack.Type.SUBTITLE, "eng", "Signs", "ass")),
            MpvTrack.Type.SUBTITLE,
            2,
        )
        val reloaded = listOf(
            track(2, MpvTrack.Type.SUBTITLE, "spa", "Dialogue", "ass"),
            track(7, MpvTrack.Type.SUBTITLE, "eng", "Signs", "ass"),
        )
        assertEquals(7, remapTrack(reloaded, remembered))
    }

    @Test
    fun `audio and subtitle numeric ids have separate namespaces`() {
        val original = listOf(
            track(1, MpvTrack.Type.AUDIO, "jpn", "Main", "aac"),
            track(1, MpvTrack.Type.SUBTITLE, "eng", "Signs", "ass"),
        )
        val subtitle = rememberTrack(original, MpvTrack.Type.SUBTITLE, 1)
        val reloaded = listOf(
            track(1, MpvTrack.Type.AUDIO, "jpn", "Main", "aac"),
            track(3, MpvTrack.Type.SUBTITLE, "eng", "Signs", "ass"),
        )
        assertEquals(3, remapTrack(reloaded, subtitle))
        assertEquals(null, remapTrack(reloaded, null)) // subtitles off
    }

    @Test
    fun `missing remembered track never selects an unrelated replacement`() {
        val remembered = rememberTrack(
            listOf(track(1, MpvTrack.Type.SUBTITLE, "eng", "Signs", "ass")),
            MpvTrack.Type.SUBTITLE,
            1,
        )
        assertEquals(null, remapTrack(listOf(track(1, MpvTrack.Type.SUBTITLE, "spa", "Dialogue", "ass")), remembered))
    }

    @Test
    fun `subtitle only sources attach once without opening an audio demuxer`() {
        assertEquals("sub-add", externalAttachCommand(RelayAuxMode.EXTERNAL_SUBTITLES))
        assertEquals("audio-add", externalAttachCommand(RelayAuxMode.EXTERNAL))
    }

    @Test(expected = IllegalStateException::class)
    fun `muxed epochs cannot attach an external demuxer`() {
        externalAttachCommand(RelayAuxMode.MUXED)
    }

    @Test(expected = IllegalStateException::class)
    fun `video only epochs cannot attach an external demuxer`() {
        externalAttachCommand(RelayAuxMode.NONE)
    }

    private fun track(
        id: Int,
        type: MpvTrack.Type,
        language: String,
        title: String,
        codec: String,
    ) = MpvTrack(id, type, language, title, codec, selected = false, external = false)

    // Bugs caught: 0, False positives: 0
    @Test
    fun `the cache state gives bytes and duration from one notification`() {
        // As mpv prints the node (abridged).
        val state = """{"seekable-ranges":[],"bof-cached":false,"eof-cached":false,"fw-bytes":104857600,""" +
            """"file-cache-bytes":0,"cache-end":512.25,"cache-duration":20.5,"underrun":false,"idle":true}"""
        val parsed = parseDemuxerCacheState(state)
        assertEquals(104_857_600L, parsed?.forwardBytes)
        assertEquals(20_500L, parsed?.cacheDurationMillis)
        // mpv has not measured a duration yet, or the cache is off.
        assertEquals(null, parseDemuxerCacheState("""{"fw-bytes":4096,"underrun":true}""")?.cacheDurationMillis)
        assertEquals(null, parseDemuxerCacheState("{}")?.forwardBytes)
        assertEquals(null, parseDemuxerCacheState("{}")?.cacheDurationMillis)
        val scientific = parseDemuxerCacheState("""{"fw-bytes":0,"cache-duration":1e3}""")
        assertEquals(0L, scientific?.forwardBytes)
        assertEquals(1_000_000L, scientific?.cacheDurationMillis)
    }
}
