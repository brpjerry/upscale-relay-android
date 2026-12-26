package org.upscalerelay.android

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.core.net.toUri
import org.upscalerelay.client.ChannelDownloadFile
import org.upscalerelay.client.DownloadFile
import org.upscalerelay.client.DownloadStorage
import org.upscalerelay.client.DownloadStorageException
import org.upscalerelay.client.SavedDownload
import org.upscalerelay.client.downloadStorageFailure
import org.upscalerelay.client.numberedNames
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Downloads in folders the user picked (Storage Access Framework). [folder] is
 * the picked tree's Uri, for new ones; those there are already stay in the
 * folder they were made in, and the app keeps its access to it.
 */
internal class DocumentDownloadStorage(
    private val resolver: ContentResolver,
    private val folder: Uri? = null,
) : DownloadStorage {
    override fun create(name: String): String = saving {
        val tree = checkNotNull(folder)
        if (resolver.persistedUriPermissions.none { it.uri == tree && it.isWritePermission }) {
            throw DownloadStorageException(FOLDER_GONE)
        }
        val directory = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val taken = names(directory)
        val free = numberedNames(name).map { it + DownloadStorage.PARTIAL_SUFFIX }.first { it.lowercase() !in taken }
        // A type of its own would have the provider add an extension to match.
        DocumentsContract.createDocument(resolver, directory, "application/octet-stream", free)?.toString()
            ?: throw DownloadStorageException(FOLDER_GONE)
    }

    override fun open(file: String): DownloadFile? {
        val uri = file.toUri()
        if (!exists(file)) return null
        return saving {
            val descriptor = try {
                resolver.openFileDescriptor(uri, "rw")
            } catch (error: IllegalArgumentException) {
                throw DownloadStorageException(NOT_IN_PLACE, error)
            } catch (error: UnsupportedOperationException) {
                throw DownloadStorageException(NOT_IN_PLACE, error)
            } catch (error: FileNotFoundException) {
                // It is there, so this is how the provider says that it cannot.
                throw DownloadStorageException(NOT_IN_PLACE, error)
            } ?: throw DownloadStorageException(NOT_IN_PLACE)
            try {
                // A pipe takes bytes in order only, and the start is written last.
                Os.lseek(descriptor.fileDescriptor, 0, OsConstants.SEEK_CUR)
            } catch (error: ErrnoException) {
                descriptor.close()
                throw DownloadStorageException(NOT_IN_PLACE, error)
            }
            val stream = ParcelFileDescriptor.AutoCloseOutputStream(descriptor)
            ChannelDownloadFile(stream.channel, stream)
        }
    }

    override fun finish(file: String, name: String): SavedDownload = saving {
        val uri = file.toUri()
        val taken = names(folderOf(uri))
        val free = numberedNames(name).first { it.lowercase() !in taken }
        // A provider that renames never replaces another file.
        val renamed = DocumentsContract.renameDocument(resolver, uri, free) ?: throw DownloadStorageException(NOT_IN_PLACE)
        SavedDownload(renamed.toString(), runCatching { text(renamed, Document.COLUMN_DISPLAY_NAME) }.getOrNull() ?: free)
    }

    override fun exists(file: String): Boolean {
        val uri = file.toUri()
        if (runCatching { text(uri, Document.COLUMN_DOCUMENT_ID) }.getOrNull() != null) return true
        // Providers have many ways to say that a file is not there, and the same
        // ones for a card that is not. Its folder tells the two apart.
        if (runCatching { text(folderOf(uri), Document.COLUMN_DOCUMENT_ID) }.getOrNull() != null) return false
        throw DownloadStorageException(OUT_OF_REACH)
    }

    override fun delete(file: String): Boolean =
        runCatching { DocumentsContract.deleteDocument(resolver, file.toUri()) || !exists(file) }
            .recoverCatching { !exists(file) }
            .getOrDefault(false)

    /**
     * Tries out everything a download needs in the picked [folder], and leaves
     * nothing behind. Fails with what to tell the user, who can then pick
     * another one before a video is lost to it.
     */
    fun check() = saving {
        var file = create("Upscale Relay test")
        try {
            // Opened again, it still has to hold what was written before.
            for (length in 0L..1L) {
                (open(file) ?: throw DownloadStorageException(NOT_IN_PLACE)).use { opened ->
                    if (opened.length != length) throw DownloadStorageException(NOT_IN_PLACE)
                    opened.write(length, ByteBuffer.wrap(byteArrayOf(1)))
                    opened.write(0, ByteBuffer.wrap(byteArrayOf(2)))
                    opened.sync()
                }
            }
            file = finish(file, "Upscale Relay test").file
        } catch (error: Exception) {
            delete(file)
            throw error
        }
        if (!delete(file)) throw DownloadStorageException(NOT_IN_PLACE)
    }

    /** The picked folder that [document] is in. */
    private fun folderOf(document: Uri): Uri =
        DocumentsContract.buildDocumentUriUsingTree(document, DocumentsContract.getTreeDocumentId(document))

    private fun names(directory: Uri): Set<String> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(
            directory, DocumentsContract.getDocumentId(directory),
        )
        return resolver.query(children, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
            buildSet {
                // SD cards do not tell names apart by case.
                while (cursor.moveToNext()) cursor.getString(0)?.let { add(it.lowercase()) }
            }
        }.orEmpty()
    }

    private fun text(document: Uri, column: String): String? =
        resolver.query(document, arrayOf(column), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

    /** Providers are other apps, and throw what they like. */
    private inline fun <T> saving(block: () -> T): T = try {
        block()
    } catch (error: DownloadStorageException) {
        throw error
    } catch (error: SecurityException) {
        throw DownloadStorageException(FOLDER_GONE, error)
    } catch (error: FileNotFoundException) {
        throw DownloadStorageException(FOLDER_GONE, error)
    } catch (error: IOException) {
        throw downloadStorageFailure(error)
    } catch (error: RuntimeException) {
        throw downloadStorageFailure(error)
    }

    private companion object {
        const val FOLDER_GONE =
            "The downloads folder cannot be used any more. Choose one again in Settings, then retry."
        const val OUT_OF_REACH =
            "The folder this download is in cannot be reached. If it is on an SD card or a drive, put that back in. " +
                "If the folder is gone, remove the download and start it again."
        const val NOT_IN_PLACE =
            "This folder's files cannot be changed in place, which a download needs. " +
                "Choose a folder on this device or its SD card."
    }
}
