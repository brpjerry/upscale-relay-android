package org.upscalerelay.client

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/**
 * Where downloads are kept. Files are named by a reference only the storage
 * understands (a path, a document's Uri), which stays valid across a restart
 * of the app. Everything here blocks, and fails with a
 * [DownloadStorageException] whose text is for the user.
 */
interface DownloadStorage {
    /** A new, empty file for a download on its way, called [name] with [PARTIAL_SUFFIX]. */
    fun create(name: String): String

    /** Opens a download on its way; null when its file is gone. */
    fun open(file: String): DownloadFile?

    /** Gives a complete download its [name], or the next free one like it. */
    fun finish(file: String, name: String): SavedDownload

    /** False only when it is certain that the file is gone; fails when its folder is out of reach. */
    fun exists(file: String): Boolean

    /** False when the file is still there. */
    fun delete(file: String): Boolean

    companion object {
        const val PARTIAL_SUFFIX = ".part"
    }
}

/** A finished download under the name it was given. */
data class SavedDownload(val file: String, val name: String)

/** The file of a download on its way: it grows at its end, and its start is written again at the end. */
interface DownloadFile : Closeable {
    val length: Long

    fun write(position: Long, bytes: ByteBuffer)

    /** Everything written is on the disk once this returns. */
    fun sync()
}

class DownloadStorageException(
    message: String,
    cause: Throwable? = null,
    /** The place takes no file of this size, however much space it has. */
    val fileTooLarge: Boolean = false,
) : IOException(message, cause)

/** [failure] for the user. What they can do something about is worth its own words. */
fun downloadStorageFailure(failure: Exception): DownloadStorageException {
    val detail = failure.message.orEmpty()
    fun says(vararg words: String) = words.any { it in detail }
    val tooLarge = says("EFBIG", "File too large")
    return DownloadStorageException(
        when {
            tooLarge -> "This folder takes no file this large. SD cards and drives formatted as FAT32 stop at 4 GB. " +
                "Choose another downloads folder in Settings, then retry."
            says("ENOSPC", "No space left", "EDQUOT") ->
                "There is not enough free space for this download. Free some up, then retry: it goes on where it stopped."
            else -> "The download could not be saved to its folder."
        },
        failure,
        fileTooLarge = tooLarge,
    )
}

/** [DownloadFile] over a channel that can write anywhere; [owner] is closed with it. */
class ChannelDownloadFile(private val channel: FileChannel, private val owner: Closeable? = null) : DownloadFile {
    override val length: Long get() = saving { channel.size() }

    override fun write(position: Long, bytes: ByteBuffer) = saving {
        var at = position
        while (bytes.hasRemaining()) at += channel.write(bytes, at)
    }

    override fun sync() = saving { channel.force(true) }

    override fun close() {
        try {
            saving { channel.close() }
        } finally {
            owner?.close()
        }
    }

    private inline fun <T> saving(block: () -> T): T = try {
        block()
    } catch (error: IOException) {
        throw downloadStorageFailure(error)
    }
}

/** Downloads in a directory of the file system. [folder] is asked every time, and throws when there is none to use. */
class FileDownloadStorage(private val folder: () -> File) : DownloadStorage {
    override fun create(name: String): String = saving {
        val directory = folder()
        Files.createDirectories(directory.toPath())
        numberedNames(name).map { File(directory, it + DownloadStorage.PARTIAL_SUFFIX) }
            .first(File::createNewFile).path
    }

    override fun open(file: String): DownloadFile? {
        if (!exists(file)) return null
        return saving {
            ChannelDownloadFile(
                FileChannel.open(File(file).toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE),
            )
        }
    }

    /** One at a time: moving a file looks for one in its way first, and another may come in between. */
    @Synchronized
    override fun finish(file: String, name: String): SavedDownload = saving {
        val from = File(file)
        numberedNames(name).firstNotNullOf { free ->
            try {
                // Never over another file: that one is the user's.
                Files.move(from.toPath(), File(from.parentFile, free).toPath())
                SavedDownload(File(from.parentFile, free).path, free)
            } catch (_: FileAlreadyExistsException) {
                null
            }
        }
    }

    override fun exists(file: String): Boolean = File(file).isFile

    override fun delete(file: String): Boolean = File(file).run { delete() || !exists() }

    private inline fun <T> saving(block: () -> T): T = try {
        block()
    } catch (error: DownloadStorageException) {
        throw error
    } catch (error: IOException) {
        throw downloadStorageFailure(error)
    } catch (error: SecurityException) {
        throw downloadStorageFailure(error)
    }
}

/** "Show.mkv", "Show (2).mkv", "Show (3).mkv" and so on. */
fun numberedNames(name: String): Sequence<String> {
    val stem = name.substringBeforeLast('.', name)
    val extension = name.removePrefix(stem)
    return sequenceOf(name) + generateSequence(2) { it + 1 }.map { "$stem ($it)$extension" }
}

/**
 * The name to save a download under: the server's [suggested] one, or one
 * made from the video's [path] in the library when it cannot be used. Never
 * more than a name, and one that every file system takes, an SD card's too.
 */
internal fun downloadFileName(suggested: String, path: String): String {
    fun stem(name: String) = name.replace('\\', '/').substringAfterLast('/').substringBeforeLast('.')
        .map { if (it < ' ' || it == '\u007f' || it in "\"*:<>?|") '_' else it }.joinToString("")
        .trim().trimEnd('.')
        .shortenedTo(MAX_STEM_BYTES)
    val stem = sequenceOf(suggested, path).map(::stem).firstOrNull { it.isNotEmpty() && !it.startsWith('.') } ?: "Video"
    return "$stem.mkv"
}

/** File systems count a name's bytes, and stop at 255. This leaves room for a number and the suffixes. */
private const val MAX_STEM_BYTES = 230

private fun String.shortenedTo(bytes: Int): String {
    var end = length
    while (substring(0, end).toByteArray().size > bytes) end -= if (end > 1 && this[end - 1].isLowSurrogate()) 2 else 1
    return substring(0, end).trimEnd()
}
