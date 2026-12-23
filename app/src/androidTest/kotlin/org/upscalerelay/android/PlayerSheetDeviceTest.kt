package org.upscalerelay.android

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** How the player's bottom sheets open and close, at any height. Needs no relay. */
@OptIn(ExperimentalMaterial3Api::class)
@RunWith(AndroidJUnit4::class)
class PlayerSheetDeviceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private var open by mutableStateOf(true)
    private var contentHeight by mutableStateOf(0.dp)
    private lateinit var sheet: SheetState

    private fun show(height: Dp) {
        check(InstrumentationRegistry.getInstrumentation().targetContext.packageName.endsWith(".debug")) {
            "Build with -PcoinstallDebug=true before running the device tests"
        }
        contentHeight = height
        compose.setContent {
            if (open) {
                sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden)
                PlayerSheet(onDismiss = { open = false }, sheet) {
                    Column(Modifier.fillMaxWidth().height(contentHeight)) { Text("Top") }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun top(): Float = compose.onNodeWithText("Top").fetchSemanticsNode().boundsInWindow.top

    private fun back() {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitForIdle()
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun aShortSheetClosesWithOneBackAlsoAfterItsHeightChanged() {
        show(40.dp)
        contentHeight = 64.dp
        compose.waitForIdle()
        assertTrue(open)
        back()
        assertFalse("one Back must close a short sheet", open)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun aFullyOpenSheetThatBecameShortClosesWithOneBack() {
        show(2_000.dp)
        compose.onNodeWithText("Top").performTouchInput {
            swipe(center, center - Offset(0f, 0.4f * compose.activity.window.decorView.height), 200)
        }
        compose.waitForIdle()
        assertEquals(SheetValue.Expanded, sheet.currentValue)
        contentHeight = 64.dp
        compose.waitForIdle()
        back()
        assertFalse("one Back must close a short sheet", open)
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun aTallSheetOpensAtHalfTheWindow() {
        show(2_000.dp)
        val window = compose.activity.window.decorView.height
        assertEquals(window / 2f, top(), window * 0.15f)
        back()
        assertFalse("Back must close a sheet that is half open", open)
    }
}
