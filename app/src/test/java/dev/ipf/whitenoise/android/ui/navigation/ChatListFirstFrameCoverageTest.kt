package dev.ipf.whitenoise.android.ui.navigation

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.ipf.whitenoise.android.notifications.setAppLockScreenVisibleForTest
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.ui.common.STARTUP_LOADING_TEST_TAG
import dev.ipf.whitenoise.android.ui.common.WARM_RESUME_USEFUL_SURFACE_TEST_TAG
import dev.ipf.whitenoise.android.ui.composableRuns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The change from the startup loading screen to the chat list on the mounted app root, one frame at a time (#5988).
 * Building the shell and its rows in one frame froze the screen, so they take a frame each, and the loading screen
 * stays until both are there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w1280dp-h800dp-mdpi")
class ChatListFirstFrameCoverageTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()
    private val app = MountedContractApp(composeRule)

    /** The shell's first frame composes no row and shows the loading screen; the next one shows bars and rows. */
    @Test fun theShellAndItsRowsAreBuiltInTwoFramesAndShownInOne() {
        app.withMountedApp(phase = AppPhase.Bootstrapping) { fixture, _ ->
            val frames = framesUntil({ app.setPhase(fixture.appState, AppPhase.Ready) }) { it.list }
            val shellFrames = frames.dropWhile { !it.shell }
            assertEquals("frames from the first shell frame to the list", 2, shellFrames.size)
            val (first, second) = shellFrames
            assertTrue("the first shell frame composes the shell", "ChatsScreen" in first.composed)
            assertFalse("the first shell frame composes no row", ROW in first.composed)
            assertTrue("the second frame composes the rows", ROW in second.composed)
            assertTrue("the loading screen stays until then", frames.dropLast(1).all { it.loading })
            assertFalse("the loading screen leaves as the list shows", second.loading)
            assertFalse("the covered shell is not read out", first.switcher)
            assertTrue("bars and rows show together", second.switcher)
            assertEquals("the covered shell is not reported as drawn", 0, first.drawnReports)
        }
    }

    /** The loading screen moves above the shell as it is, so its indicator does not start again. */
    @Test fun theLoadingScreenIsNotStartedAgainAboveTheShell() {
        app.withMountedApp(phase = AppPhase.Bootstrapping) { fixture, _ ->
            app.awaitCondition { app.shown(STARTUP_LOADING_TEST_TAG) }
            val frames = framesUntil({ app.setPhase(fixture.appState, AppPhase.Ready) }) { it.list }
            assertTrue("a frame showed the loading screen above the shell", frames.any { it.shell && it.loading })
            assertFalse("the loading screen was composed anew", frames.any { "StartupLoadingScreen" in it.composed })
        }
    }

    /** The system hears once that the app is fully drawn, after the list is there. */
    @Test fun theAppIsReportedDrawnOnceTheListIsShown() {
        app.withMountedApp(phase = AppPhase.Bootstrapping) { fixture, _ ->
            composeRule.runOnIdle { app.setPhase(fixture.appState, AppPhase.Ready) }
            app.awaitCondition { app.shown(LIST_TAG) }
            app.settle()
            assertEquals(1, app.fullyDrawnReports)
        }
    }

    /** A start on a restored Settings screen has no list to wait for, so its first frame shows it. */
    @Test fun aRestoredSettingsScreenIsNotHeld() {
        app.withMountedApp(phase = AppPhase.Bootstrapping) { fixture, holder ->
            composeRule.runOnIdle { holder.restoreSection(MainSection.Settings, SettingsDetail.Appearance) }
            val frames = framesUntil({ app.setPhase(fixture.appState, AppPhase.Ready) }) { it.shell }
            assertFalse("the first shell frame still shows the loading screen", frames.last().loading)
        }
    }

    /** Unlocking brings the list back in the shell's first frame and shows no loading screen. */
    @Test fun unlockingIsNotHeld() {
        app.withMountedApp { fixture, _ ->
            app.lock(fixture.appState)
            val frames = framesUntil({ fixture.appState.setAppLockScreenVisibleForTest(false) }) { it.shell && it.list }
            assertFalse("a frame showed the loading screen", frames.any { it.loading })
            assertTrue("the shell came without its rows", frames.none { "ChatsScreen" in it.composed && !it.list })
        }
    }

    /** What one frame shows, and the composables that ran in it. */
    private class Frame(
        val composed: List<String>,
        val loading: Boolean,
        val shell: Boolean,
        val list: Boolean,
        val switcher: Boolean,
        val drawnReports: Int,
    )

    /** Runs [boundary] with the clock held, then advances frame by frame until one is [last], and returns them all. */
    private fun framesUntil(
        boundary: () -> Unit,
        last: (Frame) -> Boolean,
    ): List<Frame> {
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.runOnUiThread {
                boundary()
                Snapshot.sendApplyNotifications()
            }
            val frames = mutableListOf<Frame>()
            val deadline = System.nanoTime() + DEADLINE_NANOS
            while (frames.lastOrNull()?.let(last) != true) {
                check(System.nanoTime() < deadline) { "The awaited frame did not come within ${frames.size} frames" }
                val composed =
                    composableRuns {
                        composeRule.mainClock.advanceTimeByFrame()
                        shadowOf(Looper.getMainLooper()).idle()
                    }
                frames += sample(composed)
            }
            return frames
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /** Reads what the current frame shows; a covered shell has no node of its own to find. */
    private fun sample(composed: List<String>): Frame =
        Frame(
            composed = composed,
            loading = app.shown(STARTUP_LOADING_TEST_TAG),
            shell = app.shown(WARM_RESUME_USEFUL_SURFACE_TEST_TAG),
            list = app.shown(LIST_TAG),
            switcher = app.shown(SWITCHER_TAG),
            drawnReports = app.fullyDrawnReports,
        )

    private companion object {
        const val ROW = "ChatListRow"
        const val LIST_TAG = "chats.list"
        const val SWITCHER_TAG = "chats.switchProfile"
        const val DEADLINE_NANOS = 20_000_000_000L
    }
}
