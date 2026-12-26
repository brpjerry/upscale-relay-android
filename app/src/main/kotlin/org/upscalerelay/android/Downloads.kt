package org.upscalerelay.android

import android.content.Context
import android.os.Environment
import android.os.SystemClock
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.upscalerelay.client.DownloadFile
import org.upscalerelay.client.DownloadListFile
import org.upscalerelay.client.DownloadManager
import org.upscalerelay.client.DownloadStorage
import org.upscalerelay.client.DownloadStorageException
import org.upscalerelay.client.FileDownloadStorage
import org.upscalerelay.client.SavedDownload

/**
 * What outlives the Activity and its ViewModel: a download goes on in
 * [DownloadService] with the app closed, and the app opened again has to see
 * the same one. One of each for the process.
 */
internal object Downloads {
    private const val TAG = "RelayDownloads"

    /** For what has to be finished although the screen that asked for it is gone. */
    val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, error -> AppLog.e(TAG, "a download action failed", error) },
    )

    private var manager: DownloadManager? = null
    private var pairedServers: PairedServers? = null

    @Synchronized
    fun manager(context: Context): DownloadManager = manager ?: run {
        val app = context.applicationContext
        val servers = pairedServers(app)
        DownloadManager(
            // Not in a backup: the files it names are not either.
            listFile = DownloadListFile(app.noBackupFilesDir.resolve("downloads.json")),
            storage = AppDownloadStorage(app),
            credentialFor = servers::credentialFor,
            log = { AppLog.i(TAG, it) },
            // nanoTime stands still while the device sleeps.
            elapsedMillis = SystemClock::elapsedRealtime,
        )
    }.also { manager = it }

    @Synchronized
    fun pairedServers(context: Context): PairedServers = pairedServers
        ?: PairedServers(context.applicationContext.noBackupFilesDir.resolve("paired-servers.json"))
            .also { pairedServers = it }
}

/**
 * The folder set in the settings for a new download, and for one there is
 * already the kind of place it is in.
 */
private class AppDownloadStorage(context: Context) : DownloadStorage {
    private val preferences = AppPreferencesStore(context)
    private val resolver = context.contentResolver

    /** A picked folder's Uri; empty for the app's own. Read here, off the main thread, as it is saved now. */
    private fun folder(): String = runBlocking { preferences.snapshot() }.downloadsFolder

    private val files = FileDownloadStorage {
        context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?: throw DownloadStorageException("This device's storage is not available right now.")
    }
    private val documents = DocumentDownloadStorage(resolver)

    private fun of(file: String): DownloadStorage = if (file.startsWith("content:")) documents else files

    override fun create(name: String): String {
        val folder = folder()
        return (if (folder.isEmpty()) files else DocumentDownloadStorage(resolver, folder.toUri())).create(name)
    }

    override fun open(file: String): DownloadFile? = of(file).open(file)
    override fun finish(file: String, name: String): SavedDownload = of(file).finish(file, name)
    override fun exists(file: String): Boolean = of(file).exists(file)
    override fun delete(file: String): Boolean = of(file).delete(file)
}
