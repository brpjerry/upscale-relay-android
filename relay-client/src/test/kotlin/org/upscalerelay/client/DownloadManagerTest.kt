package org.upscalerelay.client

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.random.Random

/** Downloads against a server that makes its files while they are fetched. */
class DownloadManagerTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = FakeServer()
    private val folder by lazy { temporary.newFolder("videos") }
    private val listFile by lazy { File(temporary.root, "downloads.json") }
    private val credentials = ConcurrentHashMap<Int, ServerCredential>()

    @After
    fun tearDown() {
        scope.cancel()
        server.close()
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a file is fetched while the server makes it, and its start again at the end`() = test {
        val video = FakeVideo(size = 700_000, head = 5_000)
        val manager = manager()
        manager.want("Shows/One.mp4")
        manager.start()
        val job = server.awaitJob("Shows/One.mp4")

        job.grow(video, 300_000)
        await("the first part arrives during the render") { partial("One.mkv").length() == 300_000L }
        val moving = manager.await { it.state == DownloadState.DOWNLOADING && (it.progress ?: 0.0) > 0.0 }
        assertEquals("fetched and made together", 300_000 / 700_000.0, moving.progress!!, 0.01)
        job.grow(video, 650_000)
        await("and the next one") { partial("One.mkv").length() == 650_000L }

        job.finish(video)
        val done = manager.await { it.state == DownloadState.DONE }
        assertEquals("One.mkv", done.name)
        assertArrayEquals(video.bytes, File(done.file!!).readBytes())
        assertEquals("only the finished file is left", listOf("One.mkv"), folder.list()!!.toList())
        await("the server may delete its copy") { job.id in server.deleted }
        assertEquals("the server's copy goes only once ours is complete", listOf(true), server.fileWasComplete)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `an app that was killed goes on where the file ends`() = test {
        val video = FakeVideo(size = 500_000, head = 4_000)
        val first = manager()
        first.want("One.mkv")
        val run = first.start()
        val job = server.awaitJob("One.mkv")
        job.grow(video, 200_000)
        await("the first part") { partial("One.mkv").length() == 200_000L }
        run.cancelAndJoin()

        server.ranges.clear()
        job.finish(video)
        val second = manager()
        second.load()
        assertEquals("the list survives", "One.mkv", second.only().path)
        second.start()
        val done = second.await { it.state == DownloadState.DONE }
        assertEquals("no byte twice, but for the start", listOf(200_000L to 499_999L, 0L to 3_999L), server.ranges.toList())
        assertArrayEquals(video.bytes, File(done.file!!).readBytes())
        assertEquals("it asked for one job only", 1, server.posts.size)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `an app killed during the last steps repeats them`() = test {
        val video = FakeVideo(size = 300_000, head = 10_000)
        val first = manager()
        first.want("One.mkv")
        val run = first.start()
        val job = server.awaitJob("One.mkv")
        job.grow(video, 300_000)
        await("every byte, but the old start") { partial("One.mkv").length() == 300_000L }
        run.cancelAndJoin()
        job.finish(video)

        val second = manager()
        second.load()
        second.start()
        val done = second.await { it.state == DownloadState.DONE }
        assertArrayEquals(video.bytes, File(done.file!!).readBytes())
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a job lost with the server's restart is asked for again, and its bytes are not mixed`() = test {
        val manager = manager()
        manager.want("One.mkv")
        manager.start()
        server.awaitJob("One.mkv").grow(FakeVideo(size = 400_000, head = 100), 250_000)
        await("the first part") { partial("One.mkv").length() == 250_000L }

        server.restart()
        val again = server.awaitJob("One.mkv")
        val video = FakeVideo(size = 350_000, head = 100)
        again.finish(video)
        val done = manager.await { it.state == DownloadState.DONE }
        assertArrayEquals(video.bytes, File(done.file!!).readBytes())
        assertEquals("one file, not two", listOf("One.mkv"), folder.list()!!.toList())
        assertEquals(2, server.posts.size)
        assertNotEquals("a new request", server.posts[0].requestId, server.posts[1].requestId)
        assertEquals("with the same settings", server.posts[0] - "request_id", server.posts[1] - "request_id")
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `an answer that got lost makes no second job`() = test {
        server.lostAnswers = 1
        val manager = manager()
        manager.want("One.mkv")
        manager.start()
        await("it asks again") { server.posts.size == 2 }
        assertEquals("the same request", server.posts[0].requestId, server.posts[1].requestId)
        val video = FakeVideo(size = 1_000, head = 10)
        server.awaitJob("One.mkv").finish(video)
        manager.await { it.state == DownloadState.DONE }
        assertEquals(1, server.made)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `cancelling deletes what is there and stops the server, at the latest when it is back`() = test {
        val manager = manager()
        manager.want("One.mkv")
        manager.want("Two.mkv")
        val run = manager.start()
        val one = server.awaitJob("One.mkv")
        val two = server.awaitJob("Two.mkv")
        one.grow(FakeVideo(size = 100_000, head = 10), 50_000)
        await("the first part") { partial("One.mkv").length() == 50_000L }

        assertTrue(manager.remove(manager.downloads.value.first().id))
        assertEquals(emptyList<String>(), folder.list()!!.toList())
        assertTrue(one.id in server.deleted)

        server.away = true
        manager.remove(manager.only().id)
        assertFalse(two.id in server.deleted)
        withTimeout(TIMEOUT_MILLIS) { run.join() } // nothing left to do
        server.away = false
        manager().releaseJobs()
        assertTrue("the restarted app still tells it", two.id in server.deleted)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a name that is taken gets a number, and the file that has it stays`() = test {
        File(folder, "One.mkv").writeText("the user's own")
        val videos = listOf("A/One.mkv", "B/One.mkv").associateWith { FakeVideo(size = 2_000, head = 10) }
        val manager = manager()
        videos.keys.forEach { manager.want(it) }
        manager.start()
        videos.forEach { (path, video) -> server.awaitJob(path).finish(video) }
        await("both are done") { manager.downloads.value.all { it.state == DownloadState.DONE } }
        assertEquals("the user's own", File(folder, "One.mkv").readText())
        assertEquals(setOf("One.mkv", "One (2).mkv", "One (3).mkv"), folder.list()!!.toSet())
        for (download in manager.downloads.value) {
            assertEquals(File(download.file!!).name, download.name)
            assertArrayEquals(videos.getValue(download.path).bytes, File(download.file).readBytes())
        }
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a file deleted behind the app's back is not mistaken for a new one of the same name`() = test {
        val manager = manager()
        manager.want("A/01.mkv")
        manager.start()
        server.awaitJob("A/01.mkv").finish(FakeVideo(size = 1_000, head = 10))
        assertTrue(File(manager.await { it.state == DownloadState.DONE }.file!!).delete())

        manager.want("B/01.mkv")
        manager.start()
        server.awaitJob("B/01.mkv").finish(FakeVideo(size = 1_000, head = 10))
        manager.await { it.path == "B/01.mkv" && it.state == DownloadState.DONE }
        assertEquals("one file, one download", "B/01.mkv", manager.only().path)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a full disk fails the download with the reason, and a retry goes on from there`() = test {
        val video = FakeVideo(size = 400_000, head = 1_000)
        val storage = LimitedStorage(FileDownloadStorage { folder }, limit = 150_000)
        val manager = manager(storage)
        manager.want("One.mkv")
        manager.start()
        val job = server.awaitJob("One.mkv")
        job.finish(video)
        val failed = manager.await { it.state == DownloadState.FAILED }
        assertTrue(failed.error, "not enough free space" in failed.error!!)

        storage.limit = Long.MAX_VALUE
        server.ranges.clear()
        val kept = partial("One.mkv").length()
        manager.retry(failed.id)
        manager.start()
        val done = manager.await { it.state == DownloadState.DONE }
        assertArrayEquals(video.bytes, File(done.file!!).readBytes())
        assertEquals("from where it stopped", kept, server.ranges.first().first)
        assertEquals("with the same job", 1, server.posts.size)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a file too large for its folder starts over in the folder chosen by then, with the same job`() = test {
        val video = FakeVideo(size = 400_000, head = 1_000)
        var chosen = temporary.newFolder("fat32")
        val storage = LimitedStorage(FileDownloadStorage { chosen }, limit = 150_000, reason = "File too large")
        val manager = manager(storage)
        manager.want("One.mkv")
        manager.start()
        server.awaitJob("One.mkv").finish(video)
        val failed = manager.await { it.state == DownloadState.FAILED }
        assertTrue(failed.error, "FAT32" in failed.error!!)
        assertEquals("nothing useless is left there", emptyList<String>(), chosen.list()!!.toList())

        chosen = folder
        storage.limit = Long.MAX_VALUE
        manager.retry(failed.id)
        manager.start()
        val done = manager.await { it.state == DownloadState.DONE }
        assertEquals(File(folder, "One.mkv").path, done.file)
        assertArrayEquals(video.bytes, File(done.file!!).readBytes())
        assertEquals("with the same job", 1, server.posts.size)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a start cut off halfway goes on too`() = test {
        val video = FakeVideo(size = 900_000, head = 600_000)
        val manager = manager()
        manager.want("One.mkv")
        manager.start()
        val job = server.awaitJob("One.mkv")
        job.grow(video, 900_000)
        await("every byte, but the old start") { partial("One.mkv").length() == 900_000L }
        server.ranges.clear()
        server.cuts = 1
        job.finish(video)
        val done = manager.await { it.state == DownloadState.DONE }
        assertArrayEquals(video.bytes, File(done.file!!).readBytes())
        val (first, second) = server.ranges.toList()
        assertEquals(0L to 599_999L, first)
        assertTrue("$second", second.first > 0 && second.second == 599_999L)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `what the server cannot make fails with its reason, and only a retry asks again`() = test {
        val manager = manager()
        manager.want("One.mkv")
        val run = manager.start()
        val job = server.awaitJob("One.mkv")
        job.grow(FakeVideo(size = 100_000, head = 10), 50_000)
        await("the first part") { partial("One.mkv").length() == 50_000L }
        job.fail("The encoder stopped.")
        val failed = manager.await { it.state == DownloadState.FAILED }
        assertEquals("The encoder stopped.", failed.error)
        withTimeout(TIMEOUT_MILLIS) { run.join() }
        assertEquals("half a video is no use", emptyList<String>(), folder.list()!!.toList())

        server.refusal = 404 to """{"error":"not_found","message":"No such video."}"""
        manager.retry(failed.id)
        manager.start()
        assertEquals("No such video.", manager.await { it.state == DownloadState.FAILED }.error)
        assertEquals("each asked once", 2, server.posts.size)
        assertNotEquals(server.posts[0].requestId, server.posts[1].requestId)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a server that takes nothing right now is asked again quietly`() = test {
        for ((status, code) in listOf(503 to "downloads_unavailable", 429 to "too_many_downloads")) {
            server.posts.clear()
            server.refusal = status to """{"error":"$code","message":"Not right now."}"""
            val manager = manager()
            manager.want("$code.mkv")
            val run = manager.start()
            await("it asks again") { server.posts.size >= 2 }
            assertEquals("the same request", 1, server.posts.map { it.requestId }.toSet().size)
            assertEquals(DownloadState.WAITING, manager.downloads.value.last().state)
            assertEquals("with the server's reason", "Not right now.", manager.downloads.value.last().note)

            server.refusal = null
            server.awaitJob("$code.mkv").finish(FakeVideo(size = 1_000, head = 10))
            manager.await { it.path == "$code.mkv" && it.state == DownloadState.DONE }
            withTimeout(TIMEOUT_MILLIS) { run.join() } // the next manager has the same list
        }
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a transfer cut off halfway goes on, and what the server says stays with the file`() = test {
        val video = FakeVideo(size = 600_000, head = 40_000)
        val manager = manager()
        manager.want("One.mkv")
        val run = manager.start()
        val job = server.awaitJob("One.mkv")
        val unreachable = scope.launch(Dispatchers.Unconfined) {
            manager.downloads.first { list -> list.any { it.note == "The server cannot be reached." } }
        }
        server.cuts = 3
        job.message = "One subtitle track was left out."
        job.finish(video)
        val done = manager.await { it.state == DownloadState.DONE }
        assertArrayEquals(video.bytes, File(done.file!!).readBytes())
        assertFalse("it never looked out of reach", unreachable.isCompleted)
        unreachable.cancelAndJoin()
        assertEquals("the same job was used", 1, server.posts.size)
        run.join()
        val next = manager()
        next.load()
        assertEquals("One subtitle track was left out.", next.only().note)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `the server is asked in the order of the list`() = test {
        val manager = manager()
        val paths = (1..6).map { "Episode $it.mkv" }
        paths.forEach { manager.want(it) }
        manager.start()
        await("all are asked for at once, not one after the other's render") { server.posts.size == paths.size }
        assertEquals(paths, server.posts.map { it.getValue("path").jsonPrimitive.content })
        assertFalse("the same video with the same settings is in the list already", manager.want(paths[2]))
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a download notices at once that its turn has come, however the one before it ended`() = test {
        listOf<Pair<String, suspend (DownloadManager, FakeServer.FakeJob) -> Unit>>(
            "done" to { _, first -> first.finish(FakeVideo(size = 1_000, head = 10)) },
            "failed" to { _, first -> first.fail("No such codec.") },
            "cancelled" to { manager, _ -> manager.remove(manager.downloads.value.first().id) },
        ).map { (how, end) ->
            async(Dispatchers.Default) {
                FakeServer().use { server ->
                    val manager = patientManager(how)
                    manager.want("One.mkv", server.port)
                    manager.want("Two.mkv", server.port)
                    manager.start()
                    val first = server.awaitJob("One.mkv")
                    first.grow(FakeVideo(size = 1_000, head = 10), 500)
                    val second = server.awaitJob("Two.mkv")
                    await("the second waits long between two looks") { second.looks >= LOOKS_TO_PATIENCE }

                    second.grow(FakeVideo(size = 1_000, head = 10), 500)
                    end(manager, first)
                    withTimeout(SOON_MILLIS) {
                        manager.downloads.first { list -> list.any { it.path == "Two.mkv" && it.state == DownloadState.DOWNLOADING } }
                    }
                }
            }
        }.awaitAll()
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a job asked for again after the server's restart is looked at as often as a new one`() = test {
        val manager = patientManager("restart")
        manager.want("One.mkv")
        manager.start()
        val before = server.awaitJob("One.mkv")
        await("it waits long between two looks") { before.looks >= LOOKS_TO_PATIENCE }

        server.restart()
        server.awaitJob("One.mkv").grow(FakeVideo(size = 1_000, head = 10), 500)
        withTimeout(SOON_MILLIS) { manager.downloads.first { it.single().state == DownloadState.DOWNLOADING } }
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a server that stays away ends the work, not the download`() = test {
        server.away = true
        val manager = manager()
        manager.want("One.mkv")
        val looks = scope.launch {
            // As the app does for a device that sleeps.
            while (true) {
                manager.lookAgain()
                delay(30)
            }
        }
        withTimeout(TIMEOUT_MILLIS) { manager.start().join() }
        looks.cancel()
        assertEquals(DownloadState.WAITING, manager.only().state)

        server.away = false
        manager.start()
        server.awaitJob("One.mkv").finish(FakeVideo(size = 1_000, head = 10))
        manager.await { it.state == DownloadState.DONE }
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a file is known by its server, not by the address that had it`() = test {
        val manager = manager()
        assertTrue(manager.want("One.mkv", identity = "id:a"))
        manager.start()
        server.awaitJob("One.mkv").finish(FakeVideo(size = 1_000, head = 10))
        manager.await { it.state == DownloadState.DONE }

        FakeServer().use { moved ->
            assertFalse("the same server elsewhere", manager.want("One.mkv", moved.port, identity = "id:a"))
        }
        assertTrue("another server in its place", manager.want("One.mkv", identity = "id:b"))
    }

    // Bugs caught: 0, False positives: 1
    @Test
    fun `a credential goes to its own server only, and nowhere else`() = test {
        FakeServer().use { other ->
            credentials[server.port] = ServerCredential("secret-of-the-first")
            server.requires = "Bearer secret-of-the-first"
            val manager = manager()
            manager.want("One.mkv")
            manager.want("Two.mkv", other.port)
            manager.start()
            val video = FakeVideo(size = 1_000, head = 10)
            server.awaitJob("One.mkv").finish(video)
            other.awaitJob("Two.mkv").finish(video)
            await("both are done") { server.deleted.size == 1 && other.deleted.size == 1 }
            assertEquals(setOf<String?>(null), other.authorization.toSet())

            // Nor does a redirect take it along.
            other.authorization.clear()
            server.redirectTo = other.port
            manager.want("Three.mkv")
            manager.start()
            val failed = manager.await { it.path == "Three.mkv" && it.state == DownloadState.FAILED }
            assertEquals(emptyList<String?>(), other.authorization.toList())

            // An unpaired device hears that it has to pair.
            server.redirectTo = null
            credentials.clear()
            manager.want("Four.mkv")
            manager.start()
            val unpaired = manager.await { it.path == "Four.mkv" && it.state == DownloadState.FAILED }
            assertTrue(unpaired.error, "pair" in unpaired.error!!)
            for (text in listOf(listFile.readText(), failed.toString(), unpaired.toString())) {
                assertFalse(text, "secret-of-the-first" in text)
            }
        }
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a damaged list costs the damaged entry, not the others`() = test {
        val manager = manager()
        manager.want("One.mkv")
        manager.want("Two.mkv")
        listFile.writeText(listFile.readText().replaceFirst("\"request_id\"", "\"lost\""))
        val next = manager()
        next.load()
        assertEquals("Two.mkv", next.only().path)
        listFile.writeText("{")
        val empty = manager()
        empty.load()
        assertEquals(emptyList<Download>(), empty.downloads.value)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a name from the server is only ever a name`() {
        assertEquals("One.mkv", downloadFileName("One.mkv", "Shows/Other.mp4"))
        assertEquals("passwd.mkv", downloadFileName("../../etc/passwd", "One.mkv"))
        assertEquals("Who_ What_.mkv", downloadFileName("Who? What*.mkv", "One.mkv"))
        assertEquals("One.mkv", downloadFileName("", "Shows/One.mp4"))
        assertEquals("One.mkv", downloadFileName("..", "Shows/One.mp4"))
        val long = downloadFileName("試".repeat(200) + ".mkv", "One.mkv")
        assertTrue(numberedNames(long).elementAt(9).plus(DownloadStorage.PARTIAL_SUFFIX).toByteArray().size <= 255)
        assertEquals(listOf("a.b.mkv", "a.b (2).mkv"), numberedNames("a.b.mkv").take(2).toList())
    }

    private fun manager(storage: DownloadStorage = FileDownloadStorage { folder }) = DownloadManager(
        listFile = DownloadListFile(listFile),
        storage = storage,
        credentialFor = { host, port -> credentials[port].takeIf { host == HOST } },
        pace = DownloadPace(pollMillis = 20, maxIdleMillis = 40, maxQueuedMillis = 40, giveUpMillis = 400),
    )

    /** With a list and a folder of its own, and pauses that double without end. */
    private fun patientManager(name: String) = DownloadManager(
        listFile = DownloadListFile(File(temporary.root, "$name.json")),
        storage = FileDownloadStorage { File(temporary.root, name) },
        credentialFor = { _, _ -> null },
        pace = DownloadPace(pollMillis = 20, maxIdleMillis = 60_000, maxQueuedMillis = 60_000, giveUpMillis = 60_000),
    )

    private suspend fun DownloadManager.want(
        path: String,
        port: Int = server.port,
        identity: String = "addr:$HOST:$port",
    ): Boolean = add(
        HOST, port, path,
        buildJsonObject {
            put("path", path)
            put("model", "Auto")
            put("quality_tier", "hevc-qp4")
        },
        historyKey = "server[$identity]:$path",
    )

    private fun DownloadManager.start(): Job = scope.launch { run() }

    private fun DownloadManager.only(): Download = downloads.value.single()

    private suspend fun DownloadManager.await(condition: (Download) -> Boolean): Download = withTimeout(TIMEOUT_MILLIS) {
        downloads.first { list -> list.any(condition) }.first(condition)
    }

    private fun partial(name: String) = File(folder, name + DownloadStorage.PARTIAL_SUFFIX)

    private suspend fun await(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TIMEOUT_MILLIS * 1_000_000
        while (!condition()) {
            assertTrue(what, System.nanoTime() < deadline)
            delay(5)
        }
    }

    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking { block() }

    private val JsonObject.requestId: String get() = getValue("request_id").jsonPrimitive.content

    /** A finished file whose first [head] bytes are zeros until it is finished. */
    private class FakeVideo(size: Int, val head: Int) {
        val bytes: ByteArray = Random.nextBytes(size).also { it.fill(1, 0, head) }
        val growing: ByteArray = bytes.copyOf().also { it.fill(0, 0, head) }
    }

    /** A disk with room for [limit] bytes a file, which gives [reason] for not taking more. */
    private class LimitedStorage(
        private val real: DownloadStorage,
        @Volatile var limit: Long,
        private val reason: String = "write failed: ENOSPC (No space left on device)",
    ) : DownloadStorage by real {
        override fun open(file: String): DownloadFile? = real.open(file)?.let { opened ->
            object : DownloadFile by opened {
                override fun write(position: Long, bytes: ByteBuffer) {
                    if (position + bytes.remaining() > limit) {
                        throw downloadStorageFailure(IOException(reason))
                    }
                    opened.write(position, bytes)
                }
            }
        }
    }

    private inner class FakeServer : AutoCloseable {
        inner class FakeJob(val id: String, val path: String, val requestId: String) {
            @Volatile var state = "queued"
            @Volatile var bytes = ByteArray(0)
            @Volatile var progress = 0.0
            @Volatile var head = 0
            @Volatile var error: String? = null
            @Volatile var message: String? = null
            @Volatile var looks = 0

            fun grow(video: FakeVideo, to: Int) {
                bytes = video.growing.copyOf(to)
                progress = to.toDouble() / video.bytes.size
                state = "rendering"
            }

            fun finish(video: FakeVideo) {
                head = video.head
                bytes = video.bytes
                progress = 1.0
                state = "ready"
            }

            fun fail(reason: String) {
                error = reason
                state = "failed"
            }

            fun toJson() = buildJsonObject {
                put("id", id)
                put("path", path)
                put("file_name", path.substringAfterLast('/').substringBeforeLast('.') + ".mkv")
                put("state", state)
                put("progress", progress)
                put("available", bytes.size)
                put("size", if (state == "ready") bytes.size else null)
                put("head_size", if (state == "ready") head else null)
                put("error", error)
                put("message", message)
            }.toString()
        }

        private val jobs = ConcurrentHashMap<String, FakeJob>()
        private val threads = Executors.newCachedThreadPool()
        val posts = CopyOnWriteArrayList<JsonObject>()
        val deleted = CopyOnWriteArrayList<String>()
        val fileWasComplete = CopyOnWriteArrayList<Boolean>()
        val ranges = CopyOnWriteArrayList<Pair<Long, Long>>()
        val authorization = CopyOnWriteArrayList<String?>()
        @Volatile var made = 0
        @Volatile var away = false
        @Volatile var lostAnswers = 0
        @Volatile var requires: String? = null
        @Volatile var redirectTo: Int? = null
        @Volatile var refusal: Pair<Int, String>? = null

        /** How many of the next file requests to cut off halfway. */
        @Volatile var cuts = 0
        private val http = HttpServer.create(InetSocketAddress(HOST, 0), 0).apply {
            executor = threads
            createContext("/") { exchange -> exchange.use { if (!away) answer(it) } }
            start()
        }
        val port: Int = http.address.port

        fun restart() = jobs.clear()

        suspend fun awaitJob(path: String): FakeJob {
            await("a job for $path") { jobs.values.any { it.path == path } }
            return jobs.values.first { it.path == path }
        }

        private fun answer(exchange: HttpExchange) {
            val given: String? = exchange.requestHeaders.getFirst("Authorization")
            authorization += given
            val parts = exchange.requestURI.path.trim('/').split('/')
            val body = exchange.requestBody.readBytes().decodeToString()
            val target = redirectTo
            when {
                target != null -> {
                    exchange.responseHeaders.add("Location", "http://$HOST:$target/downloads")
                    exchange.reply(307, "")
                }
                requires != null && given != requires ->
                    exchange.reply(401, """{"error":"pairing_required","message":"Pair this device."}""")
                exchange.requestMethod == "POST" -> post(exchange, Json.parseToJsonElement(body).jsonObject)
                exchange.requestMethod == "DELETE" -> {
                    fileWasComplete += folder.list()!!.none { it.endsWith(DownloadStorage.PARTIAL_SUFFIX) }
                    deleted += parts[1]
                    jobs.remove(parts[1])
                    exchange.sendResponseHeaders(204, -1)
                }
                else -> {
                    val job = jobs[parts[1]]
                    when {
                        job == null -> exchange.reply(404, """{"error":"unknown_download","message":"Unknown."}""")
                        parts.size == 2 -> exchange.reply(200, job.also { it.looks++ }.toJson())
                        else -> file(exchange, job)
                    }
                }
            }
        }

        @Synchronized
        private fun post(exchange: HttpExchange, request: JsonObject) {
            posts += request
            refusal?.let { (status, text) -> return exchange.reply(status, text) }
            val known = jobs.values.find { it.requestId == request.requestId }
            val job = known ?: FakeJob("job${++made}", request.getValue("path").jsonPrimitive.content, request.requestId)
                .also { jobs[it.id] = it }
            if (lostAnswers-- > 0) return // closed without an answer
            exchange.reply(if (known == null) 201 else 200, job.toJson())
        }

        private fun file(exchange: HttpExchange, job: FakeJob) {
            val (first, last) = Regex("bytes=(\\d+)-(\\d+)").matchEntire(exchange.requestHeaders.getFirst("Range"))!!
                .destructured.toList().map { it.toLong() }
            ranges += first to last
            val ready = job.state == "ready"
            val bytes = job.bytes
            if (first >= bytes.size) return exchange.reply(416, "")
            val end = minOf(last, bytes.size - 1L)
            exchange.responseHeaders.add("Content-Range", "bytes $first-$end/${if (ready) bytes.size else "*"}")
            exchange.sendResponseHeaders(206, end - first + 1)
            val length = (end - first + 1).toInt()
            if (cuts-- > 0) return exchange.responseBody.write(bytes, first.toInt(), length / 2)
            exchange.responseBody.write(bytes, first.toInt(), length)
        }

        private fun HttpExchange.reply(status: Int, text: String) {
            val bytes = text.toByteArray()
            sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) responseBody.write(bytes)
        }

        override fun close() {
            http.stop(0)
            threads.shutdownNow()
        }
    }

    private companion object {
        const val HOST = "127.0.0.1"
        const val TIMEOUT_MILLIS = 10_000L

        /** After this many looks, each after twice the pause before, the next one is 2.5 seconds away. */
        const val LOOKS_TO_PATIENCE = 7
        const val SOON_MILLIS = 2_000L
    }
}
