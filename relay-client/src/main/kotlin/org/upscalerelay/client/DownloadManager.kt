package org.upscalerelay.client

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.upscalerelay.protocol.DownloadJob
import org.upscalerelay.protocol.DownloadJobState
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** How often and how long the [DownloadManager] tries. */
data class DownloadPace(
    val pollMillis: Long = 2_000,
    /** As long as a download only waits, each poll or try comes twice as late as the one before, up to this. */
    val maxIdleMillis: Long = 30_000,
    /** The same for one in the queue of a server that answers: what is before it can end any time. */
    val maxQueuedMillis: Long = 5_000,
    /** [DownloadManager.run] ends once no server it needs has taken a request for this long. */
    val giveUpMillis: Long = 30 * 60_000,
)

/**
 * The downloads of this device: what the user asked for, how far it is, and
 * the work itself. The server makes one file after the other, and each is
 * fetched while it grows.
 *
 * Nothing moves except inside [run], which the caller keeps alive as long as
 * the system lets it. It may be cut off anywhere: the list on disk says what
 * was asked for, and the file itself how much of it is there.
 *
 * [credentialFor] is asked with the host and port a request goes to, and its
 * answer is sent there only.
 */
class DownloadManager(
    private val listFile: DownloadListFile,
    private val storage: DownloadStorage,
    private val credentialFor: (host: String, port: Int) -> ServerCredential?,
    private val log: (String) -> Unit = {},
    private val pace: DownloadPace = DownloadPace(),
    /** Counts while the device sleeps, too. */
    private val elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val list = MutableStateFlow<List<Download>>(emptyList())

    /** In the order the user asked for them. Empty until [load]. */
    val downloads: StateFlow<List<Download>> = list.asStateFlow()

    /** Jobs their servers still have to be told to forget. Guarded by [saving]. */
    private var released = emptyList<ReleasedJob>()
    private val saving = Any()
    private var saveFailed = false

    private val loading = Mutex()
    private var loaded = false
    private val editing = Mutex()
    private val running = Mutex()

    /** The work on each download, by its id. */
    private val followers = ConcurrentHashMap<String, Job>()

    /** Servers that do not answer, or take nothing right now, and since when ([elapsedMillis]). */
    private val outOfReach = ConcurrentHashMap<DownloadServer, Long>()
    private val wakeUps = MutableStateFlow(0)

    suspend fun load() = loading.withLock {
        if (loaded) return@withLock
        val contents = withContext(Dispatchers.IO) { listFile.read() }
        synchronized(saving) { released = contents.released }
        list.value = contents.downloads
        loaded = true
    }

    /**
     * Wants the video at [path] of the server at [host]:[port], made as
     * [request] ([downloadRequest]) says. [historyKey] names the video and its
     * server, the same one at another address too. False when the same is in the list
     * already; one that failed, or whose file is gone, starts over instead.
     */
    suspend fun add(host: String, port: Int, path: String, request: JsonObject, historyKey: String): Boolean {
        load()
        return editing.withLock {
            val same = list.value.find {
                it.historyKey == historyKey && it.request == request &&
                    // A file is the server's wherever that is by now; a job is only at the address that has it.
                    (it.state == DownloadState.DONE || it.host.equals(host, ignoreCase = true) && it.port == port)
            }
            when {
                same == null -> Unit
                same.state == DownloadState.FAILED -> {
                    startOver(same.id)
                    return@withLock true
                }
                same.state == DownloadState.DONE && !withContext(Dispatchers.IO) { storage.exists(same.file!!) } ->
                    list.update { all -> all.filter { it.id != same.id } }
                else -> return@withLock false
            }
            val download = Download(
                id = newId(),
                host = host,
                port = port,
                path = path,
                request = request,
                requestId = newId(),
                historyKey = historyKey,
                name = downloadFileName("", path),
            )
            list.update { it + download }
            save()
            log("asked for '${download.name}' (${download.model}, ${download.qualityTier})")
            true
        }
    }

    /** Takes up a failed download again: where it stopped if the server still has its file. */
    suspend fun retry(id: String) {
        load()
        editing.withLock { startOver(id) }
    }

    private suspend fun startOver(id: String) {
        change(id) {
            if (it.state != DownloadState.FAILED) return@change it
            it.copy(
                state = DownloadState.WAITING,
                error = null,
                requestId = if (it.jobId == null) newId() else it.requestId,
            )
        }
    }

    /**
     * Takes a download out of the list with whatever there is of its file, and
     * cancels it on its server. False when the file could not be deleted.
     */
    suspend fun remove(id: String): Boolean {
        load()
        val gone = list.getAndUpdate { all -> all.filter { it.id != id } }.find { it.id == id } ?: return true
        save()
        // Whatever it still finishes finds no entry and is cleaned up there.
        followers.remove(id)?.cancelAndJoin()
        val deleted = withContext(Dispatchers.IO) {
            listOfNotNull(gone.partial, gone.file).map(storage::delete).all { it }
        }
        // A full disk took no list before the file was gone.
        if (saveFailed) save()
        gone.jobId?.let { release(gone.server, it) }
        lookAgain() // It may be the next one's turn.
        return deleted
    }

    /** Asks again now instead of later, with reason to think that servers are back: [run] goes on for longer, too. */
    fun wake() {
        outOfReach.clear()
        lookAgain()
    }

    /** Asks again now instead of later. A server that stays away is given up as soon as before. */
    fun lookAgain() = wakeUps.update { it + 1 }

    /** Tells servers about files they no longer need to keep, as far as they answer. */
    suspend fun releaseJobs() {
        load()
        val waiting = synchronized(saving) { released }
        val silent = HashSet<DownloadServer>()
        for (job in waiting) if (job.server !in silent && !tellReleased(job)) silent += job.server
    }

    /**
     * Works on everything pending. Returns when nothing is left to do, or
     * when no server it needs has answered for [DownloadPace.giveUpMillis].
     */
    suspend fun run() = running.withLock {
        load()
        outOfReach.clear()
        try {
            withContext(Dispatchers.IO) { work() }
        } finally {
            // Nothing moves from here on, and nothing should look as if it did.
            list.update { all ->
                all.map { if (it.isPending) it.copy(state = DownloadState.WAITING, secondsLeft = null) else it }
            }
        }
    }

    private suspend fun work(): Unit = coroutineScope {
        launch { releaseJobs() }
        while (true) {
            val pending = list.value.filter { it.isPending }
            if (pending.isEmpty()) return@coroutineScope // and what still runs tells the servers
            if (!hasWork()) {
                log("no answer from the server; downloads wait")
                break
            }
            for (download in pending) {
                if (followers[download.id]?.isActive != true) {
                    followers[download.id] = launch {
                        follow(download.id)
                        lookAgain() // It may be the next one's turn.
                    }
                }
            }
            val ids = pending.map { it.id }
            withTimeoutOrNull(minOf(LOOK_AROUND_MILLIS, pace.giveUpMillis)) {
                list.first { all -> all.filter { it.isPending }.map { it.id } != ids }
            }
        }
        coroutineContext.cancelChildren()
    }

    /** Whether [run] has something to do: false for what waits for a server that was given up. */
    fun hasWork(): Boolean = list.value.any { it.isPending && !isGivenUp(it.server) }

    private fun isGivenUp(server: DownloadServer): Boolean =
        outOfReach[server]?.let { elapsedMillis() - it >= pace.giveUpMillis } == true

    /** Sees one download through. */
    private suspend fun follow(id: String) {
        var idleMillis = pace.pollMillis
        val transfer = Transfer()
        while (true) {
            val download = find(id)?.takeIf { it.isPending } ?: return
            val asked = System.nanoTime()
            val wakeUp = wakeUps.value
            val waitsFor: String? = try {
                when (step(download, transfer)) {
                    Progress.ENDED -> return
                    Progress.MOVES -> {
                        idleMillis = pace.pollMillis
                        delay(pace.pollMillis - (System.nanoTime() - asked) / 1_000_000)
                        continue
                    }
                    Progress.WAITS -> {
                        // A new job, though this may have waited long for the server or in its queue before.
                        if (download.jobId == null) idleMillis = pace.pollMillis
                        null
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: DownloadStorageException) {
                log("cannot store '${download.name}': ${error.cause ?: error.message}")
                // What there is of it would not fit any better the next time. Otherwise a retry goes on from it.
                if (error.fileTooLarge) dropPartial(id)
                return fail(id, error.message.orEmpty())
            } catch (_: UnknownDownloadException) {
                log("the server no longer knows '${download.name}'; asking again")
                forgetJob(id)
                delay(pace.pollMillis)
                continue
            } catch (error: PairingRequiredException) {
                return fail(id, "${error.message} Connect to it and pair this device, then try again.")
            } catch (error: DownloadRefusedException) {
                if (!error.passes) return fail(id, error.message.orEmpty())
                error.message
            } catch (error: IOException) {
                "The server cannot be reached."
            } catch (error: RuntimeException) {
                log("'${download.name}' failed: $error")
                return fail(id, "The server's answer about this download could not be used.")
            }
            if (waitsFor != null) {
                outOfReach.putIfAbsent(download.server, elapsedMillis())
                change(id, save = false) {
                    it.copy(state = DownloadState.WAITING, secondsLeft = null, note = waitsFor)
                }
            }
            val longest = if (waitsFor == null) pace.maxQueuedMillis else pace.maxIdleMillis
            idleMillis = idleMillis.coerceAtMost(longest)
            val woken = withTimeoutOrNull(idleMillis) { wakeUps.first { it != wakeUp } } != null
            idleMillis = if (woken) pace.pollMillis else idleMillis * 2
        }
    }

    private enum class Progress { MOVES, WAITS, ENDED }

    /** Asks how the job is and fetches what there is of its file. */
    private suspend fun step(download: Download, transfer: Transfer): Progress {
        if (download.jobId == null) awaitTurn(download)
        val client = clientFor(download.server)
        val asked = System.nanoTime()
        val job = download.jobId?.let { client.job(it) } ?: post(client, download)
        outOfReach.remove(download.server)
        val known = download.copy(
            durationSeconds = job.durationSeconds ?: download.durationSeconds,
            width = job.width ?: download.width,
            height = job.height ?: download.height,
            color = job.color ?: download.color,
            size = job.size ?: download.size,
            // Only a file that does not exist yet can still change its name.
            name = if (download.partial == null) downloadFileName(job.fileName, download.path) else download.name,
        )
        fun learned(it: Download) = it.copy(
            durationSeconds = known.durationSeconds, width = known.width, height = known.height,
            color = known.color, size = known.size, name = known.name,
        )
        change(download.id, save = known != download) { learned(it).copy(note = job.message) }
        if (job.state == DownloadJobState.FAILED) {
            log("the server failed to make '${known.name}': ${job.error}")
            forgetJob(download.id)
            fail(download.id, job.error ?: "The server could not make this video.")
            release(download.server, job.id)
            return Progress.ENDED
        }
        if (job.available == 0L) {
            show(download.id, job, 0, transfer)
            return if (job.state == DownloadJobState.QUEUED) Progress.WAITS else Progress.MOVES
        }
        val file = openPartial(download.id, known.name) ?: return Progress.ENDED
        val complete = file.use { fetch(client, download.id, job, it, transfer, until = asked + pace.pollMillis * 1_000_000) }
        if (!complete) return Progress.MOVES
        finish(client, download, known.name, job)
        return Progress.ENDED
    }

    /** The server makes the files in the order they are asked for, and that is the order of the list. */
    private suspend fun awaitTurn(download: Download) {
        list.first { all ->
            all.takeWhile { it.id != download.id }
                .none { it.isPending && it.jobId == null && it.server == download.server }
        }
    }

    private suspend fun post(client: DownloadClient, download: Download): DownloadJob {
        // Not cut off halfway: a download cancelled in this moment still has to learn which job to take back.
        val job = withContext(NonCancellable) {
            client.post(JsonObject(download.request + ("request_id" to JsonPrimitive(download.requestId)))).also { job ->
                if (!change(download.id) { it.copy(jobId = job.id) }) release(download.server, job.id)
            }
        }
        currentCoroutineContext().ensureActive()
        return job
    }

    private fun clientFor(server: DownloadServer) =
        DownloadClient(server.host, server.port, credentialFor(server.host, server.port))

    /** The download's file, a new one if there is none; null when the user no longer wants it. */
    private fun openPartial(id: String, name: String): DownloadFile? {
        find(id)?.partial?.let(storage::open)?.let { return it }
        val created = storage.create(name)
        if (!change(id) { it.copy(partial = created) }) {
            storage.delete(created)
            return null
        }
        return storage.open(created) ?: throw DownloadStorageException("The download could not be saved to its folder.")
    }

    /**
     * Appends what the server has more of, for as long as [until] (nanoTime)
     * at the least, then asks it again. True once the whole file is here,
     * with its start as the server wrote it last.
     */
    private suspend fun fetch(
        client: DownloadClient,
        id: String,
        job: DownloadJob,
        file: DownloadFile,
        transfer: Transfer,
        until: Long,
    ): Boolean {
        var have = file.length
        if (job.size != null && have > job.size!!) {
            // Not this file's bytes, whatever they are.
            dropPartial(id)
            return false
        }
        // The start is the last thing to come: while there is more, none of it is new.
        if (have != job.size) transfer.head = 0
        show(id, job, have + transfer.head, transfer)
        var shown = System.nanoTime()
        suspend fun bring(first: Long, last: Long, arrived: (Int) -> Unit): Boolean {
            val began = System.nanoTime()
            var at = first
            val ended = client.fetchWhatComes(job.id, first, last) { bytes, count ->
                file.write(at, ByteBuffer.wrap(bytes, 0, count))
                at += count
                arrived(count)
                val now = System.nanoTime()
                if (now - shown >= SHOW_NANOS) {
                    shown = now
                    show(id, job, have + transfer.head, transfer)
                }
            }
            transfer.speed.add(at - first, System.nanoTime() - began)
            return ended
        }
        while (have < job.available) {
            val last = minOf(job.available, have + SLICE_BYTES) - 1
            if (bring(have, last) { have += it } || System.nanoTime() >= until) break
        }
        show(id, job, have + transfer.head, transfer)
        if (job.state != DownloadJobState.READY || have != job.size) return false
        // The fonts are in it, so it can be large: goes on where a cut connection left it.
        val headSize = job.headSize ?: 0
        while (transfer.head < headSize) {
            if (bring(transfer.head, headSize - 1) { transfer.head += it }) return false
        }
        file.sync()
        return file.length == job.size
    }

    /**
     * True when nothing more is to be had right now. A connection cut while
     * the file comes is no failure: the server does it to a job it drops, and
     * the next poll says what became of it.
     */
    private suspend fun DownloadClient.fetchWhatComes(
        jobId: String,
        first: Long,
        last: Long,
        onBytes: (ByteArray, Int) -> Unit,
    ): Boolean = try {
        fetch(jobId, first, last, onBytes) < last - first + 1
    } catch (error: IOException) {
        when (error) {
            is DownloadStorageException, is UnknownDownloadException,
            is PairingRequiredException, is DownloadRefusedException,
            -> throw error
            else -> true
        }
    }

    private suspend fun finish(client: DownloadClient, download: Download, name: String, job: DownloadJob) {
        val partial = find(download.id)?.partial ?: return
        val saved = storage.finish(partial, name)
        val released = ReleasedJob(download.server, job.id, System.currentTimeMillis())
        synchronized(saving) { this.released += released }
        // The name was free: a download that has it already was deleted in a file manager.
        list.update { all -> all.filter { it.file != saved.file } }
        val wanted = change(download.id) {
            it.copy(
                state = DownloadState.DONE, file = saved.file, name = saved.name, partial = null, jobId = null,
                progress = null, secondsLeft = null, note = job.message,
            )
        }
        if (!wanted) storage.delete(saved.file)
        log("downloaded '${saved.name}' (${job.size} bytes)")
        tellReleased(released, client)
    }

    /**
     * One number for both halves, and the longer of their two times. [have]
     * counts every byte that came, those of the start twice.
     */
    private fun show(id: String, job: DownloadJob, have: Long, transfer: Transfer) {
        val made = job.progress ?: 0.0
        val expected = job.size?.let { it + (job.headSize ?: 0).toDouble() }
            ?: (job.available / made).takeIf { made >= ENOUGH_TO_GUESS && job.available > 0 }
        val state = when (job.state) {
            DownloadJobState.READY -> DownloadState.FINISHING
            DownloadJobState.RENDERING -> DownloadState.DOWNLOADING
            else -> DownloadState.WAITING
        }
        val transferSeconds = expected?.let { transfer.speed.secondsFor(it - have) }
        change(id, save = false) {
            it.copy(
                state = state,
                progress = expected?.let { size -> (have / size).coerceIn(0.0, 1.0) } ?: job.progress?.let { 0.0 },
                secondsLeft = when (job.state) {
                    DownloadJobState.READY -> transferSeconds
                    DownloadJobState.RENDERING -> job.etaSeconds?.let { eta -> maxOf(eta, transferSeconds ?: 0.0) }
                    else -> null
                },
            )
        }
    }

    private fun fail(id: String, reason: String) {
        change(id) {
            it.copy(state = DownloadState.FAILED, error = reason, progress = null, secondsLeft = null, note = null)
        }
    }

    /** The job is gone, and its bytes with it: another job's file is another file. */
    private fun forgetJob(id: String) {
        dropPartial(id)
        change(id) {
            it.copy(
                state = DownloadState.WAITING, jobId = null, requestId = newId(),
                progress = null, secondsLeft = null, note = null,
                size = null,
            )
        }
    }

    private fun dropPartial(id: String) {
        find(id)?.partial?.let { if (!storage.delete(it)) log("could not delete '$it'") }
        change(id) { it.copy(partial = null) }
    }

    /** Has [server] forget the job, now or whenever it next answers. */
    private suspend fun release(server: DownloadServer, jobId: String) {
        val job = ReleasedJob(server, jobId, System.currentTimeMillis())
        synchronized(saving) { released += job }
        save()
        tellReleased(job)
    }

    /** False when the server did not answer. */
    private suspend fun tellReleased(
        job: ReleasedJob,
        client: DownloadClient = clientFor(job.server),
    ): Boolean {
        val answered = try {
            client.delete(job.jobId)
            true
        } catch (_: IOException) {
            false
        }
        // The server gives a file nobody fetches up by itself after this long.
        val stale = System.currentTimeMillis() - job.since > SERVER_KEEPS_MILLIS
        if (answered || stale) {
            synchronized(saving) { released = released.filter { it.jobId != job.jobId } }
            save()
        }
        return answered
    }

    private fun find(id: String): Download? = list.value.find { it.id == id }

    /** Changes one entry; false when the user has removed it. */
    private fun change(id: String, save: Boolean = true, how: (Download) -> Download): Boolean {
        val found = list.getAndUpdate { all -> all.map { if (it.id == id) how(it) else it } }.any { it.id == id }
        if (found && save) save()
        return found
    }

    private fun save() = synchronized(saving) {
        try {
            listFile.write(DownloadListFile.Contents(list.value, released))
            saveFailed = false
        } catch (error: IOException) {
            // The downloads go on. After a restart the list is as it was last saved.
            if (!saveFailed) log("the list of downloads could not be saved: ${error.message}")
            saveFailed = true
        }
    }

    private fun newId(): String = UUID.randomUUID().toString().replace("-", "")

    private companion object {
        const val LOOK_AROUND_MILLIS = 1_000L

        /** Short enough to hear from the server in between, even over slow Wi-Fi. */
        const val SLICE_BYTES = 32L * 1024 * 1024
        const val SHOW_NANOS = 500_000_000L

        /** Before this much of a video is made, its size so far says little about the whole. */
        const val ENOUGH_TO_GUESS = 0.01
        const val SERVER_KEEPS_MILLIS = 48L * 60 * 60 * 1000
    }
}

/** What is known of a download only while it is worked on. */
private class Transfer {
    val speed = TransferSpeed()

    /** How much of the file's start came for the second time. */
    var head = 0L
}

/** How fast bytes come while they come: waiting for the server to make more does not count. */
private class TransferSpeed {
    private var bytesPerSecond = 0.0

    fun add(bytes: Long, nanos: Long) {
        // A handful of bytes measures the request, not the network.
        if (bytes < 256 * 1024 || nanos <= 0) return
        val now = bytes * 1e9 / nanos
        bytesPerSecond = if (bytesPerSecond == 0.0) now else bytesPerSecond * 0.7 + now * 0.3
    }

    fun secondsFor(bytes: Double): Double? = if (bytesPerSecond > 0) (bytes / bytesPerSecond).coerceAtLeast(0.0) else null
}
