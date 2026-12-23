package org.upscalerelay.android

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Starting the app while it is already open. Only one player can hold mpv, so
 * a second MainActivity showed a blank screen until the first was gone. Needs
 * no server.
 */
@RunWith(AndroidJUnit4::class)
class SecondStartDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val application get() = instrumentation.targetContext.applicationContext as Application

    @Before
    fun requireDebugPackage() {
        assumeTrue("use the co-installed debug app", application.packageName.endsWith(".debug"))
    }

    // Bugs caught: 0, False positives: 0
    @Test
    fun aSecondStartShowsTheRunningApp() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val created = CopyOnWriteArrayList<Activity>()
            val watcher = object : NoCallbacks() {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                    created += activity
                }
            }
            application.registerActivityLifecycleCallbacks(watcher)
            try {
                // The command from the README.
                val answer = shell("am start -W -n ${application.packageName}/${MainActivity::class.java.name}")
                assertTrue(answer, "Status: ok" in answer)
                instrumentation.waitForIdleSync()
                assertEquals("activities made by the second start", emptyList<Activity>(), created.toList())
                assertEquals(Lifecycle.State.RESUMED, scenario.state)
            } finally {
                application.unregisterActivityLifecycleCallbacks(watcher)
                instrumentation.runOnMainSync { created.forEach { it.finish() } }
            }
        }
    }

    /**
     * Closing the app and opening it again at once can clear the old view
     * model after the new one has started.
     */
    // Bugs caught: 0, False positives: 0
    @Test
    fun aViewModelClearedLateLeavesTheControlsOfTheNewerOne() {
        val olderStore = ViewModelStore()
        val factory = ViewModelProvider.AndroidViewModelFactory.getInstance(application)
        instrumentation.runOnMainSync { ViewModelProvider(olderStore, factory)[RelayViewModel::class.java] }
        try {
            val older = PlaybackBridge.controls
            assertNotNull(older)
            ActivityScenario.launch(MainActivity::class.java).use {
                val newer = PlaybackBridge.controls
                check(newer != null && newer !== older) { "the new view model did not take the controls" }
                instrumentation.runOnMainSync { olderStore.clear() }
                assertSame(newer, PlaybackBridge.controls)
            }
        } finally {
            instrumentation.runOnMainSync { olderStore.clear() }
        }
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (PlaybackBridge.controls != null) {
            check(SystemClock.elapsedRealtime() < deadline) { "the last view model left its controls behind" }
            SystemClock.sleep(20)
        }
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes().decodeToString() }

    private open class NoCallbacks : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}
