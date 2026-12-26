package org.upscalerelay.android

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import org.upscalerelay.client.Download
import org.upscalerelay.client.DownloadState

/** Upscaled videos on this device and on their way to it. Needs no server to play one. */
@Composable
internal fun DownloadsDestination(viewModel: RelayViewModel, state: RelayUiState) {
    // By id: the entry behind it changes while the question stands.
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().padding(contentPadding())) {
        DestinationHeader("Downloads", "Upscaled videos on this device")
        state.error?.let { InlineError(it, viewModel::dismissError) }
        Spacer(Modifier.height(20.dp))
        if (state.downloads.isEmpty()) {
            PlaceholderCard("Press and hold a video of the server and choose Download upscaled. It then plays here without the server.")
            return@Column
        }
        LazyColumn(
            state = rememberPersistedListState(viewModel, "downloads"),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(downloadsInScreenOrder(state.downloads), key = { it.id }) { download ->
                DownloadItem(viewModel, state, download, onDelete = { deleting = download.id })
            }
        }
    }
    state.downloads.find { it.id == deleting }?.let { download ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete this download?") },
            text = { Text("${download.name} is deleted from this device. The server keeps the original.") },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    viewModel.removeDownload(download.id)
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun DownloadItem(viewModel: RelayViewModel, state: RelayUiState, download: Download, onDelete: () -> Unit) {
    val done = download.state == DownloadState.DONE
    val failed = download.state == DownloadState.FAILED
    FileCard(
        actions = if (done) listOf(watchedAction(viewModel, state, download.historyKey)) else emptyList(),
        enabled = done && !state.busy,
        onClick = { viewModel.playDownload(download.id) },
    ) {
        Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Movie, contentDescription = "Video", tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                Text(download.name, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    download.statusLine(),
                    color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                if (download.isPending) {
                    download.progress?.let { progress ->
                        LinearProgressIndicator(
                            progress = { progress.toFloat() },
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        )
                    }
                }
                if (done) {
                    download.note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    PlaybackHistoryText(state.playbackProgress[download.historyKey])
                }
            }
            if (failed) TextButton(onClick = { viewModel.retryDownload(download.id) }) { Text("Retry") }
            if (done) {
                IconButton(onClick = onDelete) {
                    Icon(Icons.Outlined.Delete, contentDescription = "Delete ${download.name}")
                }
            } else {
                IconButton(onClick = { viewModel.removeDownload(download.id) }) {
                    Icon(
                        Icons.Outlined.Close,
                        contentDescription = (if (failed) "Remove " else "Cancel ") + download.name,
                    )
                }
            }
        }
    }
}

/** What is unfinished comes first, in the order it is worked on; then the finished ones, newest first. */
internal fun downloadsInScreenOrder(downloads: List<Download>): List<Download> =
    downloads.partition { it.state != DownloadState.DONE }.let { (unfinished, done) -> unfinished + done.asReversed() }

/** Where new downloads are saved, in Settings. */
@Composable
internal fun DownloadsFolderSetting(viewModel: RelayViewModel, state: RelayUiState) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) viewModel.setDownloadsFolder(uri)
    }
    val chosen = state.downloadsFolder.isNotEmpty()
    Text(if (chosen) folderLabel(state.downloadsFolder) else "The app's own storage")
    Text(
        if (chosen) {
            "New downloads are saved here. Files that were saved before stay where they are."
        } else {
            "Android deletes these downloads together with the app. Choose a folder to keep them."
        },
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = { picker.launch(null) }) {
            Text("Choose folder")
        }
        if (chosen) {
            OutlinedButton(onClick = { viewModel.setDownloadsFolder(null) }) { Text("Use the app's storage") }
        }
    }
}

/** A picked folder's path without its volume: "primary:Movies/Upscaled" is what its Uri says. */
private fun folderLabel(tree: String): String =
    tree.toUri().lastPathSegment?.substringAfter(':')?.takeIf { it.isNotEmpty() } ?: "The chosen folder"
