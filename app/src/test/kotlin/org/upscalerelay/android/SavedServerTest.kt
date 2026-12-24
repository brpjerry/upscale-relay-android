package org.upscalerelay.android

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Which server the app starts with. The keys are written as earlier versions
 * left them: they had a built-in address, saved one only once it was edited,
 * and recorded every connection (since 0.24).
 */
class SavedServerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val host = stringPreferencesKey("host")
    private val port = intPreferencesKey("port")
    private val lastConnection = stringPreferencesKey("history_scope_origin")

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a fresh install knows no server`() {
        assertEquals("" to "8590", startingWith())
        assertEquals("nor does the state before the settings are read", "", RelayUiState().host)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `an app that only recorded its last connection keeps that server`() {
        assertEquals("192.0.2.10" to "8590", startingWith(lastConnection to "192.0.2.10:8590"))
        assertEquals("192.0.2.10" to "9000", startingWith(lastConnection to "192.0.2.10:9000", port to 9000))
        assertEquals("2001:db8::10" to "8590", startingWith(lastConnection to "2001:db8::10:8590"))
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun `a saved address counts, whatever the last connection was`() {
        assertEquals("192.0.2.20" to "8590", startingWith(host to "192.0.2.20"))
        assertEquals(
            "192.0.2.20" to "9000",
            startingWith(host to "192.0.2.20", port to 9000, lastConnection to "192.0.2.10:8590"),
        )
        assertEquals("one the user emptied stays empty", "" to "8590",
            startingWith(host to "", lastConnection to "192.0.2.10:8590"))
    }

    /** The address and port the app shows and connects to after a launch with [saved] in its settings. */
    private fun startingWith(vararg saved: Preferences.Pair<*>): Pair<String, String> = runBlocking {
        val store = PreferenceDataStoreFactory.create { File(folder.newFolder(), "settings.preferences_pb") }
        store.updateData { preferencesOf(*saved) }
        val state = RelayUiState().withStored(AppPreferencesStore(store).snapshot())
        Pair(state.host, state.port)
    }
}
