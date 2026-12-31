package dev.ipf.whitenoise.android.ui.navigation

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentActivitySheet
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The system Back key while a sheet or dialog opened by a screen in the shell's pane frame is on top, in a host that
 * opts in to Back callbacks as MainActivity does. The system sends the key to the sheet's window, so a sheet whose
 * Back handler sits in the activity's window ignores it.
 */
@PullRequestDeviceSmoke
@OptIn(ExperimentalMaterial3Api::class)
@RunWith(AndroidJUnit4::class)
class ChatPaneSheetBackAndroidTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<BackOptInFixtureActivity>()

    private val open = mutableStateOf(true)
    private val secondStep = mutableStateOf(true)

    /** Back closes a plain sheet and leaves the screen under it open. */
    @Test
    fun systemBackClosesASheetOpenedInAPane() {
        render { WhiteNoiseModalBottomSheet({ open.value = false }) { Text(FIRST_STEP) } }
        awaitShown(FIRST_STEP)
        pressSystemBack()
        assertClosedOverThePane()
    }

    /** Back goes from a sheet's second step to its first, and the next Back closes the sheet. */
    @Test
    fun systemBackInAPanesSheetGoesBackOneStepThenCloses() {
        render {
            AgentActivitySheet(
                title = TITLE,
                onClose = { open.value = false },
                onBack = { secondStep.value = false }.takeIf { secondStep.value },
            ) { Text(if (secondStep.value) SECOND_STEP else FIRST_STEP) }
        }
        awaitShown(SECOND_STEP)
        pressSystemBack()
        awaitShown(FIRST_STEP)
        pressSystemBack()
        assertClosedOverThePane()
    }

    /** Back goes one step back in an edge-to-edge dialog like New group's, and the next Back closes the dialog. */
    @Test
    fun systemBackInAPanesFullScreenDialogGoesBackOneStepThenCloses() {
        render {
            Dialog({ open.value = false }, FULL_SCREEN) {
                BackHandler(secondStep.value) { secondStep.value = false }
                Box(Modifier.fillMaxSize()) { Text(if (secondStep.value) SECOND_STEP else FIRST_STEP) }
            }
        }
        awaitShown(SECOND_STEP)
        pressSystemBack()
        awaitShown(FIRST_STEP)
        pressSystemBack()
        assertClosedOverThePane()
    }

    /** Shows a phone's single pane, whose screen opens [surface]. */
    private fun render(surface: @Composable () -> Unit) {
        composeRule.setContent {
            WhiteNoiseTheme {
                TwoPaneChatFrame(twoPane = false, listPane = {}) {
                    Text(PANE)
                    if (open.value) surface()
                }
            }
        }
    }

    /** Presses the real Back key once the window on top has settled. */
    private fun pressSystemBack() {
        composeRule.waitForIdle()
        SystemClock.sleep(SETTLE_MS)
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressBack()
        SystemClock.sleep(SETTLE_MS)
    }

    /** Waits until [text] is on screen. */
    private fun awaitShown(text: String) {
        composeRule.waitUntil("Back or opening did not show '$text'", TIMEOUT_MS) { count(text) == 1 }
        composeRule.onNodeWithText(text).assertIsDisplayed()
    }

    /** The surface is gone and Back did not leave the screen that opened it. */
    private fun assertClosedOverThePane() {
        var left = false
        InstrumentationRegistry.getInstrumentation().runOnMainSync { left = composeRule.activity.isFinishing }
        assertFalse("Back left the screen instead of closing what was on top", left)
        composeRule.waitUntil("Back did not close what was on top", TIMEOUT_MS) { count(FIRST_STEP) == 0 }
        composeRule.onNodeWithText(PANE).assertIsDisplayed()
    }

    /** How many nodes show [text], in any window. */
    private fun count(text: String) = composeRule.onAllNodesWithText(text).fetchSemanticsNodes().size

    private companion object {
        /** The window settings New message and New group open with. */
        val FULL_SCREEN = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
        const val PANE = "Pane"
        const val TITLE = "Details"
        const val FIRST_STEP = "First step"
        const val SECOND_STEP = "Second step"
        const val TIMEOUT_MS = 5_000L
        const val SETTLE_MS = 1_000L
    }
}
