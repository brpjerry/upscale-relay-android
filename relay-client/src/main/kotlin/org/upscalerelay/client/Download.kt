package org.upscalerelay.client

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.upscalerelay.protocol.VideoColor
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

enum class DownloadState {
    /** For the server: it is out of reach, busy with another video, or not asked yet. */
    WAITING,

    /** The server makes the file, and this device fetches it at the same time. */
    DOWNLOADING,

    /** The server is done; the rest of the file is on its way. */
    FINISHING,
    DONE,
    FAILED,
}

/** One video the user wants on this device, from the moment they asked for it. */
data class Download(
    /** This device's own, unlike [jobId]. */
    val id: String,
    val host: String,
    val port: Int,
    /** The video in that server's library. */
    val path: String,
    /** What `POST /downloads` asks for, as the settings were when the user asked. */
    val request: JsonObject,
    /** Names this request to the server, so that asking again after a lost answer makes no second job. */
    val requestId: String,
    /** The app's key for the video's watch history. */
    val historyKey: String,
    /** The file's name; once done, the one it was saved under. */
    val name: String,
    val state: DownloadState = DownloadState.WAITING,
    /** The server's job for this, while there is one. */
    val jobId: String? = null,
    /** The file on its way, and the finished one ([DownloadStorage]). */
    val partial: String? = null,
    val file: String? = null,
    val size: Long? = null,
    val durationSeconds: Double? = null,
    val width: Int? = null,
    val height: Int? = null,
    /** What the file's picture is coded in; null: the server does not know. */
    val color: VideoColor? = null,
    /** Why it failed. */
    val error: String? = null,

    // How it goes right now; not kept.
    /** 0..1 over making and fetching together. */
    val progress: Double? = null,
    val secondsLeft: Double? = null,
    /** What it waits for, or what the server has to say about it; kept once it is done. */
    val note: String? = null,
) {
    /** Neither done nor given up. */
    val isPending: Boolean get() = state != DownloadState.DONE && state != DownloadState.FAILED

    val model: String? get() = (request["model"] as? JsonPrimitive)?.contentOrNull
    val qualityTier: String? get() = (request["quality_tier"] as? JsonPrimitive)?.contentOrNull

    internal val server: DownloadServer get() = DownloadServer(host, port)
}

internal data class DownloadServer(val host: String, val port: Int)

/** A job the server may forget: this device has its file, or no longer wants it. */
internal data class ReleasedJob(val server: DownloadServer, val jobId: String, val since: Long)

/** The list of downloads on disk. A damaged file or entry costs what it held, never the app's start. */
class DownloadListFile(private val file: File) {
    internal data class Contents(
        val downloads: List<Download> = emptyList(),
        val released: List<ReleasedJob> = emptyList(),
    )

    internal fun read(): Contents = runCatching {
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        fun <T : Any> entries(name: String, read: (JsonObject) -> T): List<T> =
            (root[name] as? JsonArray).orEmpty().mapNotNull { runCatching { read(it.jsonObject) }.getOrNull() }
        Contents(entries("downloads", ::downloadFrom), entries("released", ::releasedFrom))
    }.getOrDefault(Contents())

    internal fun write(contents: Contents) {
        val text = buildJsonObject {
            put("version", 1)
            put("downloads", buildJsonArray { contents.downloads.forEach { add(it.toJson()) } })
            put("released", buildJsonArray { contents.released.forEach { add(it.toJson()) } })
        }.toString()
        // Replaced in one step: a write cut short must not lose the list.
        val next = File(file.path + ".new")
        try {
            next.writeText(text)
            Files.move(next.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (error: IOException) {
            next.delete()
            throw error
        }
    }
}

private fun Download.toJson(): JsonObject = buildJsonObject {
    put("id", id)
    put("host", host)
    put("port", port)
    put("path", path)
    put("request", request)
    put("request_id", requestId)
    put("history_key", historyKey)
    put("name", name)
    put("state", if (isPending) "pending" else state.name.lowercase())
    jobId?.let { put("job_id", it) }
    partial?.let { put("partial", it) }
    file?.let { put("file", it) }
    size?.let { put("size", it) }
    durationSeconds?.let { put("duration_s", it) }
    width?.let { put("width", it) }
    height?.let { put("height", it) }
    color?.let { put("color", it.toJson()) }
    error?.let { put("error", it) }
    note?.takeIf { state == DownloadState.DONE }?.let { put("note", it) }
}

private fun downloadFrom(json: JsonObject): Download {
    fun text(name: String) = (json[name] as? JsonPrimitive)?.contentOrNull
    fun required(name: String) = requireNotNull(text(name)) { "missing '$name'" }
    val file = text("file")
    return Download(
        id = required("id"),
        host = required("host"),
        port = json.getValue("port").jsonPrimitive.int,
        path = required("path"),
        request = json.getValue("request").jsonObject,
        requestId = required("request_id"),
        historyKey = required("history_key"),
        name = required("name"),
        state = when (required("state")) {
            "done" -> DownloadState.DONE.also { requireNotNull(file) }
            "failed" -> DownloadState.FAILED
            else -> DownloadState.WAITING
        },
        jobId = text("job_id"),
        partial = text("partial"),
        file = file,
        size = json["size"]?.jsonPrimitive?.longOrNull,
        durationSeconds = json["duration_s"]?.jsonPrimitive?.doubleOrNull,
        width = json["width"]?.jsonPrimitive?.intOrNull,
        height = json["height"]?.jsonPrimitive?.intOrNull,
        color = VideoColor.fromJson(json["color"]),
        error = text("error"),
        note = text("note"),
    )
}

private fun ReleasedJob.toJson(): JsonElement = buildJsonObject {
    put("host", server.host)
    put("port", server.port)
    put("job_id", jobId)
    put("since", since)
}

private fun releasedFrom(json: JsonObject) = ReleasedJob(
    server = DownloadServer(json.getValue("host").jsonPrimitive.content, json.getValue("port").jsonPrimitive.int),
    jobId = json.getValue("job_id").jsonPrimitive.content,
    since = json["since"]?.jsonPrimitive?.longOrNull ?: 0,
)
