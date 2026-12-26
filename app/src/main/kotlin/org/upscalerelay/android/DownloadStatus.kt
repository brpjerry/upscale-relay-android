package org.upscalerelay.android

import org.upscalerelay.client.Download
import org.upscalerelay.client.DownloadState
import kotlin.math.roundToInt

/*
 * Downloads in the words the Downloads screen and the notification use.
 */

/** The line under a download's name. */
internal fun Download.statusLine(): String = when (state) {
    DownloadState.WAITING -> note ?: "Waiting for its turn"
    DownloadState.DOWNLOADING -> listOfNotNull(note ?: "Upscaling and downloading", percent(), timeLeft())
        .joinToString(" · ")
    DownloadState.FINISHING -> listOfNotNull("Upscaled, downloading the rest", percent(), timeLeft())
        .joinToString(" · ")
    DownloadState.FAILED -> error ?: "The download failed."
    DownloadState.DONE -> listOfNotNull(
        width?.let { w -> height?.let { h -> "$w×$h" } },
        "HDR".takeIf { color?.isHdr == true },
        model,
        qualityTier,
        size?.let(::formatFileSize),
    ).joinToString(" · ")
}

/** Below 100 until the file is really there. */
private fun Download.percent(): String? = progress?.let { "${(it * 100).toInt().coerceIn(0, 99)}%" }

private fun Download.timeLeft(): String? = secondsLeft?.let(::formatTimeLeft)

internal fun formatTimeLeft(seconds: Double): String {
    val minutes = (seconds / 60).roundToInt()
    return when {
        minutes < 1 -> "less than a minute left"
        minutes < 60 -> "$minutes min left"
        else -> "${minutes / 60} h ${minutes % 60} min left"
    }
}

internal fun formatFileSize(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> "%.1f GB".format(bytes / 1e9)
    else -> "${(bytes / 1e6).roundToInt().coerceAtLeast(1)} MB"
}

/** What the notification says about all pending downloads. */
internal data class DownloadNotice(
    val title: String,
    val text: String,
    /** 0..1 of the download named; null while nothing measures it. */
    val progress: Double?,
)

/**
 * The first download that moves, or the first that waits, with how many more
 * there are. Null once nothing is pending.
 */
internal fun downloadNotice(downloads: List<Download>): DownloadNotice? {
    val pending = downloads.filter { it.isPending }
    val current = pending.firstOrNull { it.isMoving } ?: pending.firstOrNull() ?: return null
    val more = if (pending.size > 1) " and ${pending.size - 1} more" else ""
    return DownloadNotice(
        title = current.name.substringBeforeLast('.') + more,
        text = current.statusLine(),
        progress = current.progress.takeIf { current.isMoving },
    )
}

/** Bytes come, or are about to: worth keeping the device and its Wi-Fi awake for. */
internal val Download.isMoving: Boolean
    get() = state == DownloadState.DOWNLOADING || state == DownloadState.FINISHING

/**
 * What auto-play goes on with after [current]: the next video of the same
 * folder of the same server that is on this device and not [watched] yet, in
 * name order as for the library.
 */
internal fun nextDownload(downloads: List<Download>, current: Download, watched: (Download) -> Boolean): Download? {
    val order = compareBy(String.CASE_INSENSITIVE_ORDER, Download::path)
    return downloads.siblingsOf(current).filter { order.compare(it, current) > 0 && !watched(it) }.minWithOrNull(order)
}

/** The video before [current], watched or not. */
internal fun previousDownload(downloads: List<Download>, current: Download): Download? {
    val order = compareBy(String.CASE_INSENSITIVE_ORDER, Download::path)
    return downloads.siblingsOf(current).filter { order.compare(it, current) < 0 }.maxWithOrNull(order)
}

private fun List<Download>.siblingsOf(download: Download): List<Download> = filter {
    it.state == DownloadState.DONE &&
        it.historyKey.removeSuffix(it.path) == download.historyKey.removeSuffix(download.path) &&
        it.path.substringBeforeLast('/', "") == download.path.substringBeforeLast('/', "")
}
