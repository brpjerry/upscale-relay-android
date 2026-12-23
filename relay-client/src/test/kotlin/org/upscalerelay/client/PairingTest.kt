package org.upscalerelay.client

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.upscalerelay.protocol.DisplaySize
import org.upscalerelay.protocol.MediaFraming
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** PROTOCOL.md §7.1 against a server that lets in paired devices only. */
class PairingTest {
    private val credential = ServerCredential("paired-tablet-credential")
    private val asked = CopyOnWriteArrayList<Asked>()
    private var pairReply: Pair<Int, String> = 200 to """{"device_id":"d1","credential":"${credential.value}"}"""
    private var letsIn = true
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            asked += Asked(exchange)
            val (code, body) = when {
                exchange.requestURI.path == "/pair" -> pairReply
                !letsIn -> 401 to """{"error":"pairing_required","message":"Pair this device."}"""
                exchange.requestURI.path == "/library" ->
                    200 to """{"tree":{"type":"directory","name":"","path":"","children":[]},"next_cursor":null}"""
                else -> 200 to """{"restart_required":false,"sessions":[]}"""
            }
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val port = server.address.port
    private val media = FakeMedia()
    private val control = FakeControl()

    @After
    fun tearDown() {
        server.stop(0)
        media.close()
    }

    // Bugs caught: 0, False positives: 0
    @Test(timeout = 20_000)
    fun `a code is exchanged for the credential`() = runBlocking {
        assertEquals(credential, pairWithServer("127.0.0.1", port, "123456", "Tablet".padEnd(80, '!')))
        val request = asked.single()
        assertEquals("POST /pair", request.line)
        assertEquals("123456", request.body["code"]?.jsonPrimitive?.content)
        assertEquals("Tablet".padEnd(64, '!'), request.body["device_name"]?.jsonPrimitive?.content)
    }

    // Bugs caught: 0, False positives: 0
    @Test(timeout = 20_000)
    fun `a refused code comes back with the server's own words`() = runBlocking {
        pairReply = 403 to """{"error":"pairing_failed","message":"That code is wrong or no longer valid."}"""
        val error = pairingError() as RelayServerException
        assertEquals("That code is wrong or no longer valid.", error.serverMessage)
        assertFalse(classifyFailure(error).recoverable)
    }

    // Bugs caught: 0, False positives: 0
    @Test(timeout = 20_000)
    fun `an answer cut short fails without quoting the credential`() = runBlocking {
        pairReply = 200 to """{"device_id":"d1","credential":"${credential.value}"""
        val error = runCatching { pairWithServer("127.0.0.1", port, "123456", "Tablet") }.exceptionOrNull()!!
        assertFalse(credential.value in error.stackTraceToString())
        assertFalse("the server was reached", classifyFailure(error).recoverable)
    }

    // Bugs caught: 0, False positives: 0
    @Test(timeout = 20_000)
    fun `a server without pairing is told apart from a refused code`() = runBlocking {
        pairReply = 404 to "404: Not Found"
        assertEquals(404, (pairingError() as RelayHttpStatusException).status)
    }

    // Bugs caught: 0, False positives: 0
    @Test(timeout = 20_000)
    fun `every request to the server shows the credential`() = runBlocking {
        val controller = controller(credential)
        try {
            controller.connect(DisplaySize(1920, 1080))
            controller.fetchLibraryPage("Shows")
            controller.awaitReleased("lost", timeoutMillis = 5_000, pollMillis = 10)
        } finally {
            controller.close()
        }
        assertEquals(listOf("GET /library", "GET /library", "GET /status"), asked.map { it.line })
        for (header in asked.map { it.authorization } + control.authorization) {
            assertEquals("Bearer ${credential.value}", header)
        }
        assertTrue("never in a URL", asked.none { credential.value in it.uri })
    }

    // Bugs caught: 0, False positives: 0
    @Test(timeout = 20_000)
    fun `without a credential the requests are as before`() = runBlocking {
        val controller = controller(credential = null)
        try {
            controller.connect(DisplaySize(1920, 1080))
        } finally {
            controller.close()
        }
        assertEquals(listOf(null, null), asked.map { it.authorization } + control.authorization)
    }

    // Bugs caught: 0, False positives: 0
    @Test(timeout = 20_000)
    fun `both kinds of refusal ask for pairing, and no retry answers them`() = runBlocking {
        val open = controller(credential)
        val shut = controller(credential)
        try {
            open.connect(DisplaySize(1920, 1080))
            letsIn = false
            val http = runCatching { open.fetchLibraryPage("Shows") }.exceptionOrNull()!!
            control.refuses = true
            val socket = runCatching { shut.connect(DisplaySize(1920, 1080)) }.exceptionOrNull()!!
            for (error in listOf(http, socket)) assertEquals(FailureKind.PAIRING_REQUIRED, classifyFailure(error))
            assertEquals(FailureKind.PAIRING_REQUIRED, shut.failure.value?.kind)
            assertFalse(FailureKind.PAIRING_REQUIRED.recoverable)
        } finally {
            open.close()
            shut.close()
        }
    }

    // Bugs caught: 0, False positives: 0
    @Test(timeout = 20_000)
    fun `the credential goes with the server's own media and not with a file of this device`() = runBlocking {
        val library = controller(credential)
        val local = controller(credential)
        try {
            library.connect(DisplaySize(1920, 1080))
            val fromServer = library.preparePlayback("Shows/Episode 01.mkv", DisplaySize(1920, 1080), requestedModel = null)
            assertTrue(fromServer.originalMediaUrl!!.startsWith("http://127.0.0.1:$port/media/"))
            assertEquals(credential, fromServer.originalMediaCredential)

            local.connect(DisplaySize(1920, 1080))
            val fromDevice = local.prepareLocalPlayback(
                source = LocalSource,
                originalMediaUrl = "http://127.0.0.1:9/document",
                display = DisplaySize(1920, 1080),
                requestedModel = null,
            )
            assertEquals("http://127.0.0.1:9/document", fromDevice.originalMediaUrl)
            assertNull(fromDevice.originalMediaCredential)
        } finally {
            library.close()
            local.close()
        }
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a credential never shows in text`() {
        assertFalse(credential.value in "$credential ${Result.success(credential)}")
        val refused = runCatching { ServerCredential("secret\nheader") }.exceptionOrNull()!!
        assertFalse("secret" in refused.stackTraceToString())
    }

    private suspend fun pairingError(): IOException =
        runCatching { pairWithServer("127.0.0.1", port, "123456", "Tablet") }.exceptionOrNull() as IOException

    private fun controller(credential: ServerCredential?) = RelaySessionController(
        host = "127.0.0.1",
        port = port,
        attachmentCacheRoot = null,
        webSocketFactory = control,
        playerConnectTimeoutMillis = 10_000,
        credential = credential,
    )

    private class Asked(exchange: HttpExchange) {
        val uri = exchange.requestURI.toString()
        val line = "${exchange.requestMethod} ${exchange.requestURI.path}"
        val authorization: String? = exchange.requestHeaders.getFirst("Authorization")
        private val text = exchange.requestBody.readBytes().decodeToString()
        val body get() = Json.parseToJsonElement(text).jsonObject
    }

    /** Lets a client in or not, and opens sessions whose audio and subtitles come from the original file. */
    private inner class FakeControl : WebSocket.Factory {
        @Volatile var refuses = false
        val authorization = CopyOnWriteArrayList<String?>()

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            authorization += request.header("Authorization")
            val socket = Connection(request, listener)
            listener.onOpen(
                socket,
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(101).message("Switching Protocols").build(),
            )
            return socket
        }

        private inner class Connection(
            private val request: Request,
            private val listener: WebSocketListener,
        ) : WebSocket {
            override fun send(text: String): Boolean {
                val reply = when (Json.parseToJsonElement(text).jsonObject["type"]?.jsonPrimitive?.content) {
                    "hello" -> if (refuses) {
                        """{"type":"error","code":"pairing_required","message":"Pair this device.","fatal":true}"""
                    } else {
                        """{"type":"capabilities","protocol_version":1,"server_name":"test",""" +
                            """"models":[{"name":"passthrough","scale_factor":1}],""" +
                            """"quality_tiers":["lossless-hevc"],"library":true}"""
                    }
                    "open_session" ->
                        """{"type":"session_opened","session_id":"s1","media_port":${media.port},""" +
                            (if ("server_file" in text) "" else """"uplink_token":"$MEDIA_TOKEN",""") +
                            """"downlink_token":"$MEDIA_TOKEN",""" +
                            """"downlink_codec":"hevc","downlink_container":"matroska","downlink_width":1920,""" +
                            """"downlink_height":1080,"epoch":0,"time_base":[1,1000],"duration_s":600.0}"""
                    "teardown" -> """{"type":"closed"}"""
                    else -> return true
                }
                listener.onMessage(this, reply)
                return true
            }

            override fun request(): Request = request
            override fun queueSize(): Long = 0
            override fun send(bytes: ByteString): Boolean = true
            override fun close(code: Int, reason: String?): Boolean = true
            override fun cancel() = Unit
        }
    }

    /** Accepts every media connection, and sends nothing. */
    private class FakeMedia : AutoCloseable {
        private val server = ServerSocket(0)
        private val sockets = CopyOnWriteArrayList<Socket>()
        val port: Int = server.localPort

        init {
            thread(name = "pairing-test-media", isDaemon = true) {
                runCatching {
                    while (true) {
                        val accepted = server.accept().also { sockets += it }
                        accepted.getInputStream().readNBytes(MediaFraming.HANDSHAKE_LENGTH)
                        accepted.getOutputStream().write(0)
                    }
                }
            }
        }

        override fun close() {
            server.close()
            sockets.forEach(Socket::close)
        }
    }

    private object LocalSource : UplinkMediaSource {
        override val videoInfo = UplinkVideoInfo(
            name = "clip.mkv", codec = "h264", extradata = null, width = 1280, height = 720,
            timeBaseNumerator = 1, timeBaseDenominator = 1000,
            averageRateNumerator = 24, averageRateDenominator = 1, durationSeconds = 10.0,
        )

        override fun openPacketReader(fromPts: Long?) = object : UplinkPacketReader {
            override fun read(): UplinkAccessUnit? = null
            override fun close() = Unit
        }

        override fun close() = Unit
    }

    private companion object {
        const val MEDIA_TOKEN = "0123456789abcdef0123456789abcdef01"
    }
}
