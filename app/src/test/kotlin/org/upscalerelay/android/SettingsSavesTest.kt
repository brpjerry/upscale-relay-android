package org.upscalerelay.android

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Settings, history and progress on their way to storage that is slow, full or damaged. */
class SettingsSavesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun stop() = scope.cancel()

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a full disk is reported once and costs only the saves it refused`() = test {
        val store = FakeStore()
        val preferences = AppPreferencesStore(store)
        val reports = CopyOnWriteArrayList<Boolean>()
        val saves = SaveQueue(scope) { _, first -> reports += first }

        store.full = true
        saves.save { preferences.setHost("refused") }
        repeat(3) { saves.save { preferences.setPlaybackPosition("local:a", 20.0 + it, 100.0) } }
        saves.inOrder { }
        assertEquals("only the first failure is news", listOf(true, false, false, false), reports.toList())

        store.full = false
        saves.save { preferences.setHost("kept") }
        saves.inOrder { }
        assertEquals("kept", preferences.snapshot().host)

        store.full = true
        saves.save { preferences.setHost("refused again") }
        saves.inOrder { }
        assertEquals("a new outage is news again", true, reports.last())
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `the last of several quick changes is the one stored`() = test {
        // The first write is the slowest: on their own they would land in reverse.
        val preferences = AppPreferencesStore(FakeStore(delaysMillis = listOf(60, 40, 20, 0)))
        val saves = SaveQueue(scope) { error, _ -> throw AssertionError(error) }
        listOf("fit", "cover", "fit", "cover").forEach { saves.save { preferences.setFitMode(it) } }
        saves.inOrder { }
        assertEquals("cover", preferences.snapshot().fitMode)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `text typed faster than it is saved is never put back`() = test {
        val typed = "192.168.20.115"
        val preferences = AppPreferencesStore(FakeStore(delaysMillis = List(typed.length) { 5L }))
        val saves = SaveQueue(scope) { error, _ -> throw AssertionError(error) }
        var ui = RelayUiState().withStored(preferences.snapshot())
        val echoes = mutableListOf<AppPreferences>()
        for (length in 1..typed.length) {
            ui = ui.copy(host = typed.take(length), port = "")
            saves.save {
                preferences.setHost(typed.take(length))
                echoes += preferences.snapshot()
            }
        }
        saves.inOrder { }
        assertEquals(typed.length, echoes.size)
        for (echo in echoes) {
            ui = ui.withStored(echo)
            assertEquals(typed, ui.host)
            assertEquals("a cleared port stays cleared while a new one is typed", "", ui.port)
        }
        assertEquals("the next launch reads what was typed", typed, RelayUiState().withStored(preferences.snapshot()).host)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `history follows the store after launch while settings do not`() {
        val chosen = AppPreferences(qualityTier = "hevc-qp18", skipSeconds = 30, lastDestination = "SETTINGS")
        val launched = RelayUiState().withStored(chosen)
        assertEquals("hevc-qp18", launched.qualityTier)
        assertEquals(30, launched.skipSeconds)
        assertEquals(TabletDestination.SETTINGS, launched.destination)

        val progress = mapOf("local:a" to PlaybackProgress(42.0, 100.0))
        val later = launched.copy(qualityTier = "lossless-hevc").withStored(
            chosen.copy(playbackPositions = progress, recentLocalUris = listOf("a")),
        )
        assertEquals("lossless-hevc", later.qualityTier)
        assertEquals(progress, later.playbackProgress)
        assertEquals(listOf("a"), later.recentLocalUris)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `an import lands after the changes made before it and reports to its caller`() = test {
        val store = FakeStore(delaysMillis = listOf(50))
        val preferences = AppPreferencesStore(store)
        val reports = CopyOnWriteArrayList<Throwable>()
        val saves = SaveQueue(scope) { error, _ -> reports += error }
        saves.save { preferences.setHost("typed") }
        saves.inOrder { preferences.importAll(AppPreferences(host = "imported")) }
        assertEquals("imported", preferences.snapshot().host)

        store.full = true
        val failed = runCatching { saves.inOrder { preferences.importAll(AppPreferences()) } }
        assertTrue(failed.exceptionOrNull() is IOException)
        assertTrue("the import shows its own error", reports.isEmpty())
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `changes made just before the app closes are still saved`() = test {
        val store = FakeStore(delaysMillis = listOf(30, 30))
        val preferences = AppPreferencesStore(store)
        val saves = SaveQueue(scope) { error, _ -> throw AssertionError(error) }
        saves.save { preferences.setHost("first") }
        saves.save { preferences.setHost("last") }
        saves.close()
        store.data.first { AppPreferencesStore(store).snapshot().host == "last" }
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a corrupt settings file becomes defaults that can be changed again`() = test {
        val file = File(folder.root, "phase_three.preferences_pb").apply { writeBytes(ByteArray(64) { 0x7f }) }
        val reports = CopyOnWriteArrayList<Throwable>()
        val preferences = AppPreferencesStore(
            PreferenceDataStoreFactory.create(emptyWhenCorrupt { reports += it }, scope = scope) { file },
        )
        assertEquals(AppPreferences(), preferences.values.first())
        assertEquals(1, reports.size)
        preferences.setHost("after")
        assertEquals("after", preferences.values.first().host)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a diagnostics file that cannot be written is reported once and written when it can be`() {
        val directory = File(folder.root, "missing")
        val file = File(directory, "latest.json")
        val reports = mutableListOf<IOException>()
        val diagnostics = DiagnosticsFile(file) { reports += it }
        repeat(3) { diagnostics.write("{}") }
        assertEquals(1, reports.size)

        directory.mkdir()
        diagnostics.write("""{"position_s":1}""")
        assertEquals("""{"position_s":1}""", file.readText())
        file.delete()
        directory.delete()
        diagnostics.write("{}")
        assertEquals("a new outage is reported again", 2, reports.size)
    }

    private fun test(body: suspend () -> Unit) = runBlocking { withTimeout(10_000) { body() } }

    /** A settings store in memory whose writes can be slow, each by its own delay, or fail. */
    private class FakeStore(delaysMillis: List<Long> = emptyList()) : DataStore<Preferences> {
        private val current = MutableStateFlow(emptyPreferences())
        private val delays = ArrayDeque(delaysMillis)
        private val lock = Mutex()

        @Volatile
        var full = false

        override val data: Flow<Preferences> = current

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            if (full) throw IOException("No space left on device")
            delay(synchronized(delays) { delays.removeFirstOrNull() } ?: 0L)
            return lock.withLock { transform(current.value).also { current.value = it } }
        }
    }
}
