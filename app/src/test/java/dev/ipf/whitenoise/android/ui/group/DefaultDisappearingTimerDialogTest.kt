package dev.ipf.whitenoise.android.ui.group

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.espresso.Espresso
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Settings default disappearing timer dialog's in-place Custom editor (#4349). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en")
class DefaultDisappearingTimerDialogTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val picks = mutableListOf<Long>()
    private var dismissals = 0

    /** Set applies the edited custom duration. */
    @Test
    fun setAppliesTheEditedDraft() {
        showDialog()
        openCustomAndEdit()
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_SET_TAG).performClick()
        composeRule.runOnIdle {
            assertEquals(1, picks.size)
            assertNotEquals(SAVED_SECS, picks.single())
        }
    }

    /** The Back button discards the draft, so reopening Custom and pressing Set keeps the saved timer. */
    @Test
    fun backButtonDiscardsTheDraft() {
        showDialog()
        openCustomAndEdit()
        composeRule.onNodeWithText("Back").performClick()
        assertReopenedCustomStartsFromTheSavedTimer()
    }

    /** System Back discards the draft the same way. */
    @Test
    fun systemBackDiscardsTheDraft() {
        showDialog()
        openCustomAndEdit()
        Espresso.pressBack()
        assertReopenedCustomStartsFromTheSavedTimer()
    }

    /** Shows the dialog with [SAVED_SECS] as the saved default, recording picks and dismissals. */
    private fun showDialog() {
        composeRule.setContent {
            WhiteNoiseTheme {
                DefaultDisappearingTimerDialog(
                    currentSecs = SAVED_SECS,
                    explainer = "New chats start with this timer.",
                    onDismiss = { dismissals++ },
                    onPick = { picks += it },
                )
            }
        }
        composeRule.waitForIdle()
    }

    /** Opens Custom and moves the draft one step away from the saved timer. */
    private fun openCustomAndEdit() {
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).performScrollTo().performClick()
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_INCREASE_TAG).performClick()
        composeRule.waitForIdle()
    }

    /** Reopens Custom and presses Set: an unchanged duration closes without a pick. */
    private fun assertReopenedCustomStartsFromTheSavedTimer() {
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_PAGE_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).performScrollTo().performClick()
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_SET_TAG).performClick()
        composeRule.runOnIdle {
            assertEquals(emptyList<Long>(), picks)
            assertEquals(1, dismissals)
        }
    }

    private companion object {
        /** Three hours, a saved custom default the editor can step up from. */
        const val SAVED_SECS = 10_800L
    }
}
