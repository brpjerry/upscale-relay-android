package org.upscalerelay.android

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.upscalerelay.client.SessionState

/** The first start, before the app knows a server. Needs no relay; what was saved is put back. */
@RunWith(AndroidJUnit4::class)
class FirstStartDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    // Bugs caught: 0, False positives: 0
    @Test
    fun withoutAnAddressTheAppAsksForOneAndConnectsNowhere() {
        val context = instrumentation.targetContext
        check(context.packageName.endsWith(".debug")) {
            "Build with -PcoinstallDebug=true before running the device tests"
        }
        val preferences = AppPreferencesStore(context)
        val original = runBlocking { preferences.snapshot() }
        try {
            runBlocking {
                preferences.setHost("")
                preferences.setLastDestination("")
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var model: RelayViewModel
                scenario.onActivity { model = ViewModelProvider(it)[RelayViewModel::class.java] }
                compose.waitUntil(20_000) { model.ui.value.preferencesLoaded }
                assertEquals(TabletDestination.SERVER, model.ui.value.destination)
                compose.onNodeWithText("Enter the server's address").assertIsDisplayed()
                compose.onNode(hostField).assert(markedWrong.not())

                // Coming back re-makes a dead connection, but here there was none.
                scenario.moveToState(Lifecycle.State.CREATED)
                // The app counts as left only a moment after its screen is.
                compose.waitUntil(10_000) {
                    ProcessLifecycleOwner.get().lifecycle.currentStateFlow.value == Lifecycle.State.CREATED
                }
                scenario.moveToState(Lifecycle.State.RESUMED)
                compose.waitForIdle()
                assertEquals(SessionState.DISCONNECTED, model.ui.value.sessionState)
                assertNull(model.ui.value.error)

                compose.onNode(hostField).performTextInput("a")
                compose.onNode(hostField).performTextClearance()
                compose.onNode(hostField).assert(markedWrong)
            }
        } finally {
            runBlocking {
                preferences.setHost(original.host)
                preferences.setLastDestination(original.lastDestination)
            }
        }
    }

    private val hostField = hasSetTextAction() and hasText("Server host")
    private val markedWrong = SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)
}
