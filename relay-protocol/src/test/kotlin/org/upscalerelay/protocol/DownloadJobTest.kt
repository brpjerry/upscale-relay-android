package org.upscalerelay.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The download jobs of `POST /downloads` and `GET /downloads/{id}`, as the server writes them. */
class DownloadJobTest {
    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
    private fun job(fields: String) = DownloadJob.fromJson(json("""{"id":"0123456789abcdef0123456789abcdef",$fields}"""))

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a job is read in every state the server can put it in`() {
        val queued = job(
            """"path":"Shows/One.mp4","file_name":"One.mkv","state":"queued","progress":null,"fps":null,"eta_s":null,
            "message":"Building the engine","available":0,"size":null,"head_size":null,"duration_s":null,"width":null,
            "height":null,"bit_depth":null,"color":null,"model":"Auto","quality_tier":"hevc-qp4","error":null,"new":1""",
        )
        assertEquals(DownloadJobState.QUEUED, queued.state)
        assertEquals("One.mkv", queued.fileName)
        assertEquals("Building the engine", queued.message)
        assertNull(queued.progress)
        assertNull(queued.size)

        val ready = job(
            """"file_name":"One.mkv","state":"ready","progress":1.0,"available":5000000000,"size":5000000000,
            "head_size":4096,"duration_s":1420.5,"width":3840,"height":2160,
            "color":{"primaries":9,"transfer":16,"matrix":9,"range":"limited"}""",
        )
        assertEquals(5_000_000_000, ready.size)
        assertEquals(4096L, ready.headSize)
        assertTrue(ready.color!!.isHdr)

        assertEquals("No space", job(""""state":"failed","error":"No space"""").error)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a job that cannot be followed is refused`() {
        // The id goes into a URL; a finished file is checked against its size.
        for (text in listOf(
            """{"id":"../status","state":"queued"}""",
            """{"state":"queued"}""",
            """{"id":"abc","state":"paused"}""",
            """{"id":"abc","state":"ready","available":10}""",
        )) {
            assertThrows(text, IllegalArgumentException::class.java) { DownloadJob.fromJson(json(text)) }
        }
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `downloads are offered only by a server that says so`() {
        fun offered(field: String) = Capabilities.fromJson(
            json("""{"protocol_version":1,"server_name":"s","models":[],"quality_tiers":["lossless-hevc"]$field}"""),
        ).downloads
        assertTrue(offered(""","downloads":true"""))
        for (field in listOf("", ""","downloads":false""", ""","downloads":"true"""", ""","downloads":{}""")) {
            assertFalse(field, offered(field))
        }
    }
}
