package org.upscalerelay.android

import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Pairing on the screen, with a server on this device that lets in paired devices only. */
@RunWith(AndroidJUnit4::class)
class PairingDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    // Bugs caught: 0, False positives: 0
    @Test
    fun aCodePairsOnceUntilTheServerTakesItBack() = withPairingRelay { relay ->
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitText("This server only lets in paired devices.")
            // The wrong code's last digit differs from the right one's.
            enter(relay.pairingCode.dropLast(1) + (relay.pairingCode.last().digitToInt() + 1) % 10)
            awaitText(FakeRelay.WRONG_CODE)

            // Off to where the code is shown, and back.
            scenario.moveToState(Lifecycle.State.CREATED)
            SystemClock.sleep(AWAY_MILLIS)
            scenario.moveToState(Lifecycle.State.RESUMED)
            val end = SystemClock.elapsedRealtime() + AWAY_MILLIS
            while (SystemClock.elapsedRealtime() < end) assertEquals("the answer stands", 1, count(FakeRelay.WRONG_CODE))
            enter(relay.pairingCode)
            awaitText("show.mkv")
            assertEquals("the form is gone", 0, count("Pairing code"))
        }

        relay.turnedAway.clear()
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitText("show.mkv")
            awaitText("Connected")
            assertEquals("every request showed the credential", emptyList<String>(), relay.turnedAway)

            relay.revoke()
            awaitText("This server no longer accepts this tablet. Pair it again.")
            compose.onNodeWithText("Local").performClick()
            awaitText("Local files")
            enter(relay.pairingCode)
            compose.waitUntil(20_000) { count("Pairing code") == 0 }
            compose.onNodeWithText("Server").performClick()
            awaitText("show.mkv")
        }
    }

    private fun enter(code: String) {
        compose.onNode(hasText("Pairing code") and hasSetTextAction()).performTextReplacement(code)
        compose.onNodeWithText("Pair").assertIsDisplayed().performClick()
    }

    private fun count(text: String) = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().size

    private fun awaitText(text: String) = compose.waitUntil(20_000) { count(text) > 0 }

    /** The server is the app's own while [body] runs; its address and pairing are put back after. */
    private fun withPairingRelay(body: (FakeRelay) -> Unit) {
        check(context.packageName.endsWith(".debug")) { "Build with -PcoinstallDebug=true first" }
        val preferences = AppPreferencesStore(context)
        val original = runBlocking { preferences.snapshot() }
        val paired = context.noBackupFilesDir.resolve("paired-servers.json")
        val pairedBefore = paired.takeIf { it.isFile }?.readText()
        try {
            FakeRelay(library = mapOf("" to listOf(FakeEntry("show.mkv"))), pairing = true).use { relay ->
                runBlocking {
                    preferences.setHost("127.0.0.1")
                    preferences.setPort(relay.port)
                    preferences.setLastDestination(TabletDestination.SERVER.name)
                }
                body(relay)
            }
        } finally {
            runBlocking {
                preferences.setHost(original.host)
                preferences.setPort(original.port)
                preferences.setLastDestination(original.lastDestination)
            }
            if (pairedBefore == null) paired.delete() else paired.writeText(pairedBefore)
        }
    }

    private companion object {
        /** The app counts as left 0.7 seconds after its screen goes. */
        const val AWAY_MILLIS = 2_000L
    }
}
