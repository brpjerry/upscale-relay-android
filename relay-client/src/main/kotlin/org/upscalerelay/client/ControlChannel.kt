package org.upscalerelay.client

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.upscalerelay.protocol.BufferTarget
import org.upscalerelay.protocol.Capabilities
import org.upscalerelay.protocol.DisplaySize
import org.upscalerelay.protocol.DisplayTarget
import org.upscalerelay.protocol.HighBitDepth
import org.upscalerelay.protocol.LibraryPage
import org.upscalerelay.protocol.ServerStatus
import org.upscalerelay.protocol.MediaFraming
import org.upscalerelay.protocol.SeekProgress
import java.io.Closeable
import java.io.FileOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.Base64

internal class ControlChannel(
    private val host: String,
    private val port: Int,
    private val onFailure: (Throwable) -> Unit,
    private val webSocketFactory: WebSocket.Factory? = null,
    private val teardownTimeoutMillis: Long = TEARDOWN_TIMEOUT_MILLIS,
    private val credential: ServerCredential? = null,
) : Closeable {
    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(10, TimeUnit.SECONDS)
        .build()
    private val pending = ConcurrentHashMap<String, PendingReply>()
    private val opened = CompletableDeferred<Unit>()
    private val closed = AtomicBoolean(false)
    private val lastActivityNanos = AtomicLong(System.nanoTime())
    private val terminalError = AtomicReference<Throwable?>(null)
    private val serverSessionRequested = AtomicBoolean(false)
    private val teardownAcknowledged = AtomicBoolean(false)
    private val teardownMutex = Mutex()
    private lateinit var webSocket: WebSocket

    /**
     * The server closed this connection with 4001: another connection
     * resumed its session (§1.2). That session is lost to this client, and
     * taking it back would only start a tug of war.
     */
    @Volatile
    var takenOver: Boolean = false
        private set

    /**
     * Invoked (from OkHttp's reader thread) with the server's loading text on
     * every session_progress keepalive, and with null once the pending open
     * resolves. Each keepalive also refreshes the open_session inactivity
     * deadline — a first-use TensorRT engine build runs minutes and must not
     * trip the timeout while the server is visibly working.
     */
    @Volatile
    var onOpeningProgress: ((String?) -> Unit)? = null

    @Volatile
    var onSeekProgress: ((SeekProgress) -> Unit)? = null

    /** Neither closed here nor lost. */
    val isOpen: Boolean
        get() = !closed.get() && terminalError.get() == null

    suspend fun connect(display: DisplaySize): Capabilities {
        val request = serverRequest(controlUrl()).build()
        // A redirect could take the connection, and a resume token sent on
        // it, to another host or port (§1.2): an upgrade answered with one
        // fails instead.
        val factory = webSocketFactory ?: client.newBuilder().followRedirects(false).build()
        webSocket = factory.newWebSocket(request, Listener())
        deadline(15_000, "control connect") { opened.await() }
        val reply = request(
            expectedType = "capabilities",
            timeoutMillis = 30_000,
            message = buildJsonObject {
                put("type", "hello")
                put("protocol_version", MediaFraming.PROTOCOL_VERSION)
                put("client_name", "relay-android-phase5")
                put("display", buildJsonObject {
                    put("w", display.width)
                    put("h", display.height)
                })
            },
        )
        return Capabilities.fromJson(reply)
    }

    suspend fun fetchLibrary(
        path: String = "",
        cursor: String? = null,
        limit: Int = 100,
        sort: String? = null,
    ): LibraryPage {
        val url = httpUrl("library").newBuilder()
            .addQueryParameter("path", path)
            .addQueryParameter("limit", limit.toString())
            .apply { if (cursor != null) addQueryParameter("cursor", cursor) }
            .apply { if (sort != null) addQueryParameter("sort", sort) }
            .build()
        return LibraryPage.fromJson(getJson(url, "GET /library", 30_000))
    }

    /** Sessions the server still holds and whether a native teardown failed. */
    suspend fun fetchStatus(): ServerStatus =
        ServerStatus.fromJson(getJson(httpUrl("status"), "GET /status", 10_000))

    /** Exchanges the code a server shows for a credential (§7.1). */
    suspend fun pair(code: String, deviceName: String): ServerCredential {
        val body = buildJsonObject {
            put("code", code)
            put("device_name", deviceName.take(DEVICE_NAME_LENGTH))
        }
        val request = Request.Builder().url(httpUrl("pair"))
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val reply = try {
            requestJson(request, "POST /pair", 15_000)
        } catch (_: IllegalArgumentException) {
            null // The parser's own error would quote the credential.
        }
        val value = reply?.get("credential")?.let { it as? JsonPrimitive }?.contentOrNull
            ?: throw IllegalArgumentException("The server's answer to the code was not usable. Try again with a new code.")
        return ServerCredential(value)
    }

    /** A request that shows the server this device is paired. Only attachments have a token of their own. */
    private fun serverRequest(url: HttpUrl): Request.Builder = Request.Builder().url(url)
        .apply { credential?.let { header("Authorization", it.authorization) } }

    private suspend fun getJson(url: HttpUrl, what: String, timeoutMillis: Long): JsonObject =
        requestJson(serverRequest(url).build(), what, timeoutMillis)

    /** One bounded request, cancelled together with its caller. */
    private suspend fun requestJson(request: Request, what: String, timeoutMillis: Long): JsonObject {
        return deadline(timeoutMillis, what) {
            coroutineScope {
                val call = client.newCall(request)
                call.timeout().timeout(timeoutMillis, TimeUnit.MILLISECONDS)
                val transfer = async(Dispatchers.IO) {
                    call.execute().use {
                        if (!it.isSuccessful) throw refusal(what, it)
                        json.parseToJsonElement(it.body.string()).jsonObject
                    }
                }
                try {
                    transfer.await()
                } finally {
                    if (!transfer.isCompleted) {
                        call.cancel()
                        withContext(NonCancellable) { runCatching { transfer.await() } }
                    }
                }
            }
        }
    }

    /** Pairing refusals come with words for the user; any other status is only a number. */
    private fun refusal(what: String, response: Response): IOException {
        val body = runCatching { json.parseToJsonElement(response.body.string()).jsonObject }.getOrNull()
        val code = body?.get("error")?.let { it as? JsonPrimitive }?.contentOrNull
        val message = body?.get("message")?.let { it as? JsonPrimitive }?.contentOrNull.orEmpty()
        return when (code) {
            PairingRequiredException.CODE -> PairingRequiredException(message)
            "pairing_failed" -> RelayServerException(code, message)
            else -> RelayHttpStatusException(what, response.code)
        }
    }

    suspend fun openSession(
        path: String,
        model: String,
        display: DisplaySize,
        qualityTier: String,
        fitMode: String,
        resizeAlgorithm: String?,
        requestMuxedAuxTracks: Boolean,
        requestCachedAttachments: Boolean,
        highBitDepth: HighBitDepth? = null,
        displayTarget: DisplayTarget? = null,
        bufferTargetMillis: Long? = null,
        resume: Boolean = false,
    ): JsonObject = request(
        expectedType = "session_opened",
        timeoutMillis = 240_000,
        keepalive = true,
        message = serverFileOpenMessage(
            path = path,
            model = model,
            display = display,
            qualityTier = qualityTier,
            fitMode = fitMode,
            resizeAlgorithm = resizeAlgorithm,
            requestMuxedAuxTracks = requestMuxedAuxTracks,
            requestCachedAttachments = requestCachedAttachments,
            highBitDepth = highBitDepth,
            displayTarget = displayTarget,
            bufferTargetMillis = bufferTargetMillis,
            resume = resume,
        ),
    )

    suspend fun openUplinkSession(
        video: UplinkVideoInfo,
        model: String,
        display: DisplaySize,
        qualityTier: String,
        fitMode: String,
        resizeAlgorithm: String?,
        highBitDepth: HighBitDepth? = null,
        displayTarget: DisplayTarget? = null,
        bufferTargetMillis: Long? = null,
        resume: Boolean = false,
    ): JsonObject = request(
        expectedType = "session_opened",
        timeoutMillis = 240_000,
        keepalive = true,
        message = buildJsonObject {
            put("type", "open_session")
            put("source", "uplink")
            put("file", buildJsonObject {
                put("name", video.name)
                video.durationSeconds?.let { put("duration_s", it) }
                if (video.chapters.isNotEmpty()) {
                    put("chapters", kotlinx.serialization.json.buildJsonArray {
                        video.chapters.forEach { chapter ->
                            add(buildJsonObject {
                                put("start_s", chapter.startSeconds)
                                chapter.endSeconds?.let { put("end_s", it) }
                                chapter.title?.let { put("title", it) }
                            })
                        }
                    })
                }
            })
            put("video", buildJsonObject {
                put("codec", video.codec)
                video.extradata?.takeIf(ByteArray::isNotEmpty)?.let {
                    put("extradata_b64", Base64.getEncoder().encodeToString(it))
                }
                put("width", video.width)
                put("height", video.height)
                put("time_base", kotlinx.serialization.json.buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive(video.timeBaseNumerator))
                    add(kotlinx.serialization.json.JsonPrimitive(video.timeBaseDenominator))
                })
                if (video.averageRateNumerator != null && video.averageRateDenominator != null) {
                    put("avg_rate", kotlinx.serialization.json.buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive(video.averageRateNumerator))
                        add(kotlinx.serialization.json.JsonPrimitive(video.averageRateDenominator))
                    })
                }
                // Optional and additive: absent means square pixels.
                video.anamorphicSampleAspect()?.let { (numerator, denominator) ->
                    put("sample_aspect_ratio", kotlinx.serialization.json.buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive(numerator))
                        add(kotlinx.serialization.json.JsonPrimitive(denominator))
                    })
                }
                // §3.5 and §3.6: what the server needs before any frame decodes.
                video.color?.let { put("color", it.toJson()) }
                video.bitDepth?.takeIf { it in 8..16 }?.let { put("bit_depth", it) }
                video.staticHdr?.toJson()?.let { put("hdr", it) }
                video.dolbyVision?.let { put("dolby_vision", it.toJson()) }
                if (video.hdr10Plus) put("hdr10plus", true)
            })
            put("model", model)
            put("quality_tier", qualityTier)
            put("display", buildJsonObject {
                put("w", display.width)
                put("h", display.height)
            })
            put("fit_mode", fitMode)
            if (!resizeAlgorithm.isNullOrBlank()) put("resize_algorithm", resizeAlgorithm)
            putColorRequest(highBitDepth, displayTarget)
            putSessionRequest(bufferTargetMillis, resume)
        },
    )

    /**
     * Takes over a session held for a resume (§1.2), in place of
     * open_session on this connection. A refusal is a [RelayServerException]
     * with code `resume_failed`.
     */
    suspend fun resumeSession(sessionId: String, resumeToken: String): JsonObject = request(
        expectedType = "session_resumed",
        timeoutMillis = RESUME_REPLY_TIMEOUT_MILLIS,
        message = buildJsonObject {
            put("type", "resume_session")
            put("session_id", sessionId)
            put("resume_token", resumeToken)
        },
    )

    fun play() = send(buildJsonObject { put("type", "play") })

    fun pause() = send(buildJsonObject { put("type", "pause") })

    /** [displayTarget] names the display for this epoch on a session that negotiated one (§3.6). */
    suspend fun seek(targetPts: Long, epoch: Int, displayTarget: DisplayTarget? = null): JsonObject = request(
        expectedType = "seek_ready",
        timeoutMillis = 60_000,
        message = buildJsonObject {
            put("type", "seek")
            put("target_pts", targetPts)
            put("epoch", epoch)
            displayTarget?.let { put("display_target", it.toJson()) }
        },
        accept = { message -> message["epoch"]?.jsonPrimitive?.intOrNull == epoch },
    )

    fun mediaUrl(path: String): String = HttpUrl.Builder()
        .scheme("http")
        .host(host)
        .port(port)
        .addPathSegment("media")
        .addPathSegments(path.trimStart('/'))
        .build()
        .toString()

    /** Authenticated bounded transfer; the bearer token never enters a URL or error text. */
    suspend fun fetchAttachment(
        sha256: String,
        token: String,
        destination: Path,
        maxBytes: Long,
    ): Long = coroutineScope {
        // OkHttp's invalid-header exception quotes its value. Reject locally so
        // a malformed server token cannot leak into ordinary failure reporting.
        require(isHeaderSafe(token)) { "invalid attachment authorization token" }
        val url = httpUrl("attachments").newBuilder().addPathSegment(sha256).build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .build()
        val call = client.newCall(request)
        call.timeout().timeout(120, TimeUnit.SECONDS)
        val transfer = async(Dispatchers.IO) {
            call.execute().use {
                if (!it.isSuccessful) {
                    throw IOException("attachment fetch failed with HTTP ${it.code}")
                }
                var received = 0L
                FileOutputStream(destination.toFile()).use { output ->
                    val input = it.body.byteStream()
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        received += count
                        if (received > maxBytes) {
                            throw IOException("attachment body exceeds declared size")
                        }
                        output.write(buffer, 0, count)
                    }
                    output.flush()
                    output.fd.sync()
                }
                received
            }
        }
        try {
            transfer.await()
        } finally {
            if (!transfer.isCompleted) {
                call.cancel()
                // Do not return cancellation to teardown until the blocking
                // response reader has observed Call.cancel() and closed its fd.
                withContext(NonCancellable) { runCatching { transfer.await() } }
            }
        }
    }

    /** [targetMillis] replaces the session's buffer target from this report on (§5); null keeps it. */
    fun bufferReport(bufferedMillis: Long, targetMillis: Long? = null) = send(buildJsonObject {
        put("type", "buffer_report")
        put("buffered_ms", bufferedMillis.coerceAtLeast(0))
        BufferTarget.normalize(targetMillis)?.let { put("buffer_target_ms", it) }
    })

    suspend fun teardown() = teardownMutex.withLock {
        try {
            if (serverSessionRequested.get() && !teardownAcknowledged.get()) {
                terminalError.get()?.let { throw it }
                if (closed.get()) throw IOException("control channel closed before teardown")
                request(
                    expectedType = "closed",
                    timeoutMillis = teardownTimeoutMillis,
                    message = buildJsonObject { put("type", "teardown") },
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (error is RelayServerException && error.code == "server_restart_required") throw error
            throw TeardownUnconfirmedException(error)
        } finally {
            close()
        }
    }

    private suspend fun request(
        expectedType: String,
        timeoutMillis: Long,
        message: JsonObject,
        accept: (JsonObject) -> Boolean = { true },
        keepalive: Boolean = false,
    ): JsonObject {
        val waiter = CompletableDeferred<JsonObject>()
        val reply = PendingReply(waiter, accept)
        check(pending.putIfAbsent(expectedType, reply) == null) {
            "request for '$expectedType' is already pending"
        }
        try {
            if (message["type"]?.jsonPrimitive?.content in SESSION_REQUESTS) {
                serverSessionRequested.set(true)
            }
            lastActivityNanos.set(System.nanoTime())
            send(message)
            if (!keepalive) {
                return deadline(timeoutMillis, "'$expectedType' reply") { waiter.await() }
            }
            // Inactivity deadline: session_progress keepalives push it out,
            // so a server that is visibly working (TensorRT engine build)
            // never times out while a silent one still fails.
            while (true) {
                kotlinx.coroutines.withTimeoutOrNull(KEEPALIVE_POLL_MILLIS) { waiter.await() }
                    ?.let { return it }
                val idleMillis = (System.nanoTime() - lastActivityNanos.get()) / 1_000_000
                if (idleMillis > timeoutMillis) {
                    throw SocketTimeoutException(
                        "'$expectedType' reply: no progress for $timeoutMillis ms",
                    )
                }
            }
        } finally {
            pending.remove(expectedType, reply)
        }
    }

    /**
     * withTimeout that surfaces as an IOException. TimeoutCancellationException
     * extends CancellationException, and letting it escape makes callers treat
     * an ordinary network timeout as their own coroutine being cancelled.
     */
    private suspend fun <T> deadline(millis: Long, what: String, block: suspend () -> T): T {
        // Convert only our own deadline; cancellation of an enclosing operation stays cancellation.
        val result = withTimeoutOrNull(millis) { DeadlineResult(block()) }
            ?: throw SocketTimeoutException("$what timed out after $millis ms")
        return result.value
    }

    private fun send(message: JsonObject) {
        terminalError.get()?.let { throw it }
        check(!closed.get()) { "control channel is closed" }
        if (!webSocket.send(message.toString())) {
            terminalError.get()?.let { throw it }
            if (takenOver) throw SessionTakenOverException()
            error("control WebSocket rejected message")
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val error = IOException("control channel closed")
        opened.completeExceptionally(error)
        pending.values.forEach { it.deferred.completeExceptionally(error) }
        pending.clear()
        if (::webSocket.isInitialized) webSocket.cancel()
        client.dispatcher.cancelAll()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private fun httpUrl(path: String): HttpUrl = HttpUrl.Builder()
        .scheme("http")
        .host(host)
        .port(port)
        .addPathSegment(path)
        .build()

    private fun controlUrl(): HttpUrl = httpUrl("control")

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened.complete(Unit)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val message = runCatching { json.parseToJsonElement(text).jsonObject }
                .getOrElse {
                    fail(IOException("invalid control JSON", it))
                    return
                }
            try {
                handleMessage(message)
            } catch (error: Throwable) {
                fail(IOException("invalid control message", error))
            }
        }

        private fun handleMessage(message: JsonObject) {
            val type = message["type"]?.jsonPrimitive?.contentOrNull ?: return
            if (type == "session_progress") {
                if (!pending.containsKey("session_opened")) return
                lastActivityNanos.set(System.nanoTime())
                val text = message["message"]?.jsonPrimitive?.contentOrNull
                val elapsed = message["elapsed_s"]?.jsonPrimitive?.doubleOrNull
                onOpeningProgress?.invoke(
                    when {
                        text == null -> null
                        elapsed != null -> "$text (${elapsed.toInt()} s)"
                        else -> text
                    },
                )
                return
            }
            if (type == "seek_progress") {
                // Optional diagnostics are best effort; unknown/new fields must not abort playback.
                runCatching { SeekProgress.fromJson(message) }.getOrNull()?.let {
                    onSeekProgress?.invoke(it)
                }
                return
            }
            if (type == "error") {
                val code = message["code"]?.jsonPrimitive?.contentOrNull ?: "server_error"
                val text = message["message"]?.jsonPrimitive?.contentOrNull ?: "unknown server error"
                val error = if (code == PairingRequiredException.CODE) {
                    PairingRequiredException(text)
                } else {
                    RelayServerException(code, text)
                }
                pending.values.forEach { it.deferred.completeExceptionally(error) }
                pending.clear()
                if (message["fatal"]?.toString() == "true") fail(error)
                return
            }
            val reply = pending[type] ?: return
            if (reply.accept(message) && pending.remove(type, reply)) {
                if (type == "closed") teardownAcknowledged.set(true)
                reply.deferred.complete(message)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (code == CLOSE_SESSION_TAKEN_OVER) takenOver = true
            if (!teardownAcknowledged.get()) {
                fail(if (code == CLOSE_SESSION_TAKEN_OVER) {
                    SessionTakenOverException()
                } else if (code == 1011 && reason.contains("restart required", ignoreCase = true)) {
                    RelayServerException("server_restart_required", "Server native cleanup failed; restart the server")
                } else {
                    IOException("control channel closed: $code $reason")
                })
            }
            webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!closed.get() && !teardownAcknowledged.get()) fail(IOException("control channel closed: $code $reason"))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            fail(t)
        }

        private fun fail(error: Throwable) {
            if (closed.get() || teardownAcknowledged.get() || !terminalError.compareAndSet(null, error)) return
            // The owner hears of the loss before any waiter does: a seek
            // whose reply this connection will never carry must find the
            // resume (§1.2) already under way when its wait fails.
            if (!closed.get()) onFailure(error)
            if (!opened.isCompleted) opened.completeExceptionally(error)
            pending.values.forEach { it.deferred.completeExceptionally(error) }
            pending.clear()
        }
    }
}

private const val KEEPALIVE_POLL_MILLIS = 2_000L
private const val RESUME_REPLY_TIMEOUT_MILLIS = 30_000L

/** The server keeps no more of a device's name (§7.1). */
private const val DEVICE_NAME_LENGTH = 64

/** Requests that give this connection a server session, which a teardown must then release. */
private val SESSION_REQUESTS = setOf("open_session", "resume_session")

/** The server closed a connection whose session another connection resumed (§1.2). */
internal const val CLOSE_SESSION_TAKEN_OVER = 4001
internal const val TEARDOWN_TIMEOUT_MILLIS = 30_000L
private data class DeadlineResult<T>(val value: T)

private data class PendingReply(
    val deferred: CompletableDeferred<JsonObject>,
    val accept: (JsonObject) -> Boolean,
)

/** The server refused; [serverMessage] is what it said about it. */
open class RelayServerException protected constructor(
    val code: String,
    val serverMessage: String,
    text: String,
) : IOException(text) {
    constructor(code: String, serverMessage: String) : this(code, serverMessage, "$code: $serverMessage")
}

/** Another control connection resumed this one's session (§1.2): it is not this client's any more. */
class SessionTakenOverException : IOException("The session was resumed on another connection")

/** The server answered a request, but not with what was asked for. */
class RelayHttpStatusException(what: String, val status: Int) : IOException("$what failed with HTTP $status")

internal fun serverFileOpenMessage(
    path: String,
    model: String,
    display: DisplaySize,
    qualityTier: String,
    fitMode: String,
    resizeAlgorithm: String?,
    requestMuxedAuxTracks: Boolean,
    requestCachedAttachments: Boolean,
    highBitDepth: HighBitDepth? = null,
    displayTarget: DisplayTarget? = null,
    bufferTargetMillis: Long? = null,
    resume: Boolean = false,
): JsonObject = buildJsonObject {
    require(!requestCachedAttachments || requestMuxedAuxTracks) {
        "cached attachments require muxed auxiliary tracks"
    }
    put("type", "open_session")
    put("source", buildJsonObject {
        put("type", "server_file")
        put("path", path)
    })
    put("file", buildJsonObject { put("name", path) })
    put("model", model)
    put("quality_tier", qualityTier)
    put("display", buildJsonObject {
        put("w", display.width)
        put("h", display.height)
    })
    put("fit_mode", fitMode)
    if (!resizeAlgorithm.isNullOrBlank()) put("resize_algorithm", resizeAlgorithm)
    if (requestMuxedAuxTracks) {
        put("aux_tracks", "muxed")
        put("aux_attachments", if (requestCachedAttachments) "cached" else "embedded")
    }
    putColorRequest(highBitDepth, displayTarget)
    putSessionRequest(bufferTargetMillis, resume)
}

/**
 * open_session's buffer target (§5), sent as the server applies it, and its
 * request to be held through a lost control connection (§1.2; the caller has
 * checked capabilities.session_resume).
 */
private fun JsonObjectBuilder.putSessionRequest(bufferTargetMillis: Long?, resume: Boolean) {
    BufferTarget.normalize(bufferTargetMillis)?.let { put("buffer_target_ms", it) }
    if (resume) put("resume", true)
}

/**
 * open_session's deep-colour request (§3.5) and display (§3.6). The server
 * maps only for a session that also asked for deep colour, so a display is
 * never sent alone. The caller has checked what the server advertises.
 */
private fun JsonObjectBuilder.putColorRequest(highBitDepth: HighBitDepth?, displayTarget: DisplayTarget?) {
    if (highBitDepth == null) return
    put("high_bit_depth", highBitDepth.wire)
    displayTarget?.let { put("display_target", it.toJson()) }
}
