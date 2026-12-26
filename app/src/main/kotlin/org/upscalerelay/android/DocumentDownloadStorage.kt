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
 * Downloads in a folder the user picked (Storage Access Framework). [folder]
 * is the picked tree's Uri as it is set now; downloads made before it changed
 * stay where they are, and the app keeps its access to those folders.
 */
internal class DocumentDownloadStorage(
    private val resolver: ContentResolver,
    private val folder: () -> Uri,
) : DownloadStorage {
    override fun create(name: String): String = saving {
        val tree = folder()
        if (resolver.persistedUriPermissions.none { it.uri == tree && it.isWritePermission }) {
            throw DownloadStorageException(FOLDER_GONE)
        }
        create(tree, name)
    }

    private fun create(tree: Uri, name: String): String {
        val directory = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val taken = names(directory)
        val free = numberedNames(name).map { it + DownloadStorage.PARTIAL_SUFFIX }.first { it.lowercase() !in taken }
        // A type of its own would have the provider add an extension to match.
        return DocumentsContract.createDocument(resolver, directory, "application/octet-stream", free)?.toString()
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
        val directory = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
        val taken = names(directory)
        val free = numberedNames(name).first { it.lowercase() !in taken }
        // Null: the document kept its Uri. A provider that renames never replaces another file.
        val renamed = DocumentsContract.renameDocument(resolver, uri, free) ?: uri
        SavedDownload(renamed.toString(), text(renamed, Document.COLUMN_DISPLAY_NAME) ?: free)
    }

    override fun exists(file: String): Boolean =
        runCatching { text(file.toUri(), Document.COLUMN_DOCUMENT_ID) != null }.getOrDefault(false)

    override fun delete(file: String): Boolean = try {
        DocumentsContract.deleteDocument(resolver, file.toUri()) || !exists(file)
    } catch (_: FileNotFoundException) {
        true
    } catch (_: SecurityException) {
        false // The app has lost its access; the file may well be there.
    } catch (_: RuntimeException) {
        !exists(file)
    }

    /**
     * Tries out everything a download needs in the picked folder [tree], and
     * leaves nothing behind. Fails with what to tell the user, who can then
     * pick another one before a video is lost to it.
     */
    fun check(tree: Uri) = saving {
        var file = create(tree, "Upscale Relay test")
        try {
            (open(file) ?: throw DownloadStorageException(NOT_IN_PLACE)).use { opened ->
                opened.write(0, ByteBuffer.wrap(byteArrayOf(1, 2)))
                opened.write(0, ByteBuffer.wrap(byteArrayOf(3)))
                if (opened.length != 2L) throw DownloadStorageException(NOT_IN_PLACE)
            }
            file = finish(file, "Upscale Relay test").file
        } finally {
            delete(file)
        }
    }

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
        const val NOT_IN_PLACE =
            "This folder's files cannot be changed in place, which a download needs. " +
                "Choose a folder on this device or its SD card."
    }
}
