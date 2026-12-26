package org.upscalerelay.client

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.upscalerelay.protocol.DownloadJob
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The server has no such job (any more): it was restarted, or gave the file up. */
internal class UnknownDownloadException : IOException("The server does not know this download")

/** The server said no, for a reason that ends the download or passes: its [status] tells which. */
internal class DownloadRefusedException(val status: Int, message: String) : IOException(message) {
    /** Too many downloads, a restart due, no space: the same request may succeed later. */
    val passes: Boolean get() = status == 429 || status >= 500
}

/**
 * The download routes of one server. [credential] goes to exactly that host
 * and port, in the header: a redirect is an error, never followed.
 */
internal class DownloadClient(
    private val host: String,
    private val port: Int,
    private val credential: ServerCredential?,
) {
    /** Asks for a job, or for the one a request with the same `request_id` made before. */
    suspend fun post(request: JsonObject): DownloadJob = send(
        request("downloads").post(request.toString().toRequestBody(JSON)).build(),
    ) { it.job() }

    suspend fun job(id: String): DownloadJob = send(request("downloads", id).build()) { it.job() }

    /** Ends the job and deletes its file on the server, whether or not it still has them. */
    suspend fun delete(id: String) {
        try {
            send(request("downloads", id).delete().build()) { }
        } catch (_: UnknownDownloadException) {
        }
    }

    /**
     * Hands [onBytes] what exists now of the bytes [first] to [last], in
     * order, and returns how many those were.
     */
    suspend fun fetch(id: String, first: Long, last: Long, onBytes: (ByteArray, Int) -> Unit): Long {
        val request = request("downloads", id, "file").header("Range", "bytes=$first-$last").build()
        return send(request, nothingThere = 0L) { response ->
            val start = response.header("Content-Range")?.let(CONTENT_RANGE::find)?.groupValues?.get(1)?.toLongOrNull()
            require(response.code == 206 && start == first) { "The server sent another part of the file than was asked for." }
            val body = response.body.byteStream()
            val chunk = ByteArray(CHUNK_BYTES)
            var left = last - first + 1
            while (left > 0) {
                val count = body.read(chunk, 0, minOf(chunk.size.toLong(), left).toInt())
                if (count < 0) break
                onBytes(chunk, count)
                left -= count
            }
            last - first + 1 - left
        }
    }

    private fun request(vararg path: String): Request.Builder = Request.Builder().url(serverUrl(host, port, *path))
        .apply { credential?.let { header("Authorization", it.authorization) } }

    /** Runs [request] and [read]s its answer, until the caller is cancelled. */
    private suspend fun <T> send(
        request: Request,
        nothingThere: T? = null,
        read: (Response) -> T,
    ): T = coroutineScope {
        val call = http.newCall(request)
        val answer = async(Dispatchers.IO) {
            call.execute().use { response ->
                when {
                    response.isSuccessful -> read(response)
                    response.code == 416 && nothingThere != null -> nothingThere
                    else -> throw refusal(response)
                }
            }
        }
        try {
            answer.await()
        } catch (cancelled: CancellationException) {
            call.cancel() // the scope then waits for the answer to end
            throw cancelled
        }
    }

    private fun refusal(response: Response): IOException {
        val body = runCatching { Json.parseToJsonElement(response.peekBody(MAX_ERROR_BYTES).string()).jsonObject }.getOrNull()
        fun text(name: String) = (body?.get(name) as? JsonPrimitive)?.contentOrNull
        val code = text("error")
        return when {
            code == PairingRequiredException.CODE -> PairingRequiredException(text("message").orEmpty())
            response.code == 404 && response.request.method != "POST" -> UnknownDownloadException()
            else -> DownloadRefusedException(
                response.code,
                text("message")?.ifBlank { null } ?: "The server refused the download (HTTP ${response.code}).",
            )
        }
    }

    private fun Response.job(): DownloadJob = DownloadJob.fromJson(Json.parseToJsonElement(body.string()).jsonObject)

    private companion object {
        val JSON = "application/json".toMediaType()
        val CONTENT_RANGE = Regex("^bytes (\\d+)-")
        const val CHUNK_BYTES = 256 * 1024
        const val MAX_ERROR_BYTES = 64L * 1024

        /** One pool for all downloads. A server that says nothing for this long is asked again. */
        val http = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
