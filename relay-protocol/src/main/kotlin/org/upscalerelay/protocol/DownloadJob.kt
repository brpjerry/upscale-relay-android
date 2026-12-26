package org.upscalerelay.protocol

import kotlinx.serialization.json.JsonObject

/** Where the server is with a [DownloadJob]. */
enum class DownloadJobState(val wire: String) {
    QUEUED("queued"),
    RENDERING("rendering"),
    READY("ready"),
    FAILED("failed"),
}

/**
 * One upscaled file the server renders for a download, as `POST /downloads`
 * and `GET /downloads/{id}` describe it. The file can be fetched while it
 * grows: [available] bytes exist now. The muxer fills in its header last, so
 * once the job is ready the first [headSize] bytes differ from what a client
 * fetched before, and have to be fetched again.
 */
data class DownloadJob(
    val id: String,
    val fileName: String,
    val state: DownloadJobState,
    /** 0..1; null while the server cannot tell. */
    val progress: Double?,
    val etaSeconds: Double?,
    /** What the server says it is doing, such as building an engine on first use. */
    val message: String?,
    val available: Long,
    /** Both are there once the job is ready. */
    val size: Long?,
    val headSize: Long?,
    val durationSeconds: Double?,
    val width: Int?,
    val height: Int?,
    val color: VideoColor?,
    /** Why it failed. */
    val error: String?,
) {
    companion object {
        private val ID = Regex("[A-Za-z0-9_-]{1,64}")

        /** Throws [IllegalArgumentException] for a job no client could follow. */
        fun fromJson(value: JsonObject): DownloadJob {
            val id = value["id"].wireString()?.takeIf(ID::matches)
            // The id becomes part of a URL.
            require(id != null) { "The server described a download without a usable id." }
            val state = value["state"].wireString().let { wire -> DownloadJobState.entries.find { it.wire == wire } }
            require(state != null) { "The server described a download in an unknown state." }
            val size = value["size"].wireLong()?.takeIf { it > 0 }
            require(state != DownloadJobState.READY || size != null) {
                "The server finished a download without saying how large it is."
            }
            return DownloadJob(
                id = id,
                fileName = value["file_name"].wireString().orEmpty(),
                state = state,
                progress = value["progress"].wireNumber()?.coerceIn(0.0, 1.0),
                etaSeconds = value["eta_s"].wireNumber()?.takeIf { it >= 0 },
                message = value["message"].wireString()?.ifBlank { null },
                available = value["available"].wireLong()?.coerceAtLeast(0) ?: 0,
                size = size,
                headSize = value["head_size"].wireLong()?.coerceIn(0, size ?: 0),
                durationSeconds = value["duration_s"].wireNumber()?.takeIf { it > 0 },
                width = value["width"].wireInt()?.takeIf { it > 0 },
                height = value["height"].wireInt()?.takeIf { it > 0 },
                color = VideoColor.fromJson(value["color"]),
                error = value["error"].wireString()?.ifBlank { null },
            )
        }
    }
}
