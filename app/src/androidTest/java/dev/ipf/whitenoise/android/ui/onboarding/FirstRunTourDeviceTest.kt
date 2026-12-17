package dev.ipf.whitenoise.android.ui.onboarding

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.messages.FOCUSED_OVERLAY_FRAME_TEST_TAG
import dev.ipf.whitenoise.android.ui.settings.LEARN_NEXT_BUTTON_TAG
import dev.ipf.whitenoise.android.ui.settings.LEARN_PRACTICE_REPLY_TAG
import dev.ipf.whitenoise.android.ui.settings.LEARN_PRACTICE_SHEET_TAG
import dev.ipf.whitenoise.android.ui.settings.LearnScreen
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.cancel
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the real first-launch routes with no accounts, network or retained setup preferences. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class FirstRunTourDeviceTest {
    @get:Rule
    val rule = createAndroidComposeRule<BackOptInFixtureActivity>()

    /** Back closes the practice menu, then the practice sheet, then exits the tour without committing setup. */
    @Test
    fun backClosesPracticeMenuThenExitsTour() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val context = rule.activity.applicationContext
        val preferencesName = "first-run-tour-${System.nanoTime()}"
        val state =
            rule.runOnUiThread {
                WhiteNoiseAppState(
                    context,
                    DraftStore.forContext(context),
                    { null },
                    emptyList(),
                    "",
                    marmotRuntimeFactory = { error("The tour must stay offline") },
                    schedulePushWakeRecovery = { false },
                    preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE),
                )
            }
        try {
            rule.setContent { WhiteNoiseTheme { FirstRunChatsScreen(state, "Cedar Wren") } }
            rule.onNodeWithTag("first_run.group").performScrollTo().assertIsDisplayed()
            rule.onNodeWithTag("first_run.learn").performScrollTo().performClick()
            repeat(LearnScreen.Reply.ordinal) {
                rule.onNodeWithTag(LEARN_NEXT_BUTTON_TAG).performClick()
                rule.waitForIdle()
            }
            rule.onNodeWithTag(LEARN_PRACTICE_REPLY_TAG).performScrollTo().performClick()
            rule.waitUntil(5_000) {
                rule.onAllNodesWithTag(LEARN_PRACTICE_SHEET_TAG).fetchSemanticsNodes().isNotEmpty()
            }
            rule
                .onNodeWithText(context.getString(R.string.learn_example_message))
                .performScrollTo()
                .performTouchInput { longClick() }
            rule.onNodeWithTag(FOCUSED_OVERLAY_FRAME_TEST_TAG).assertIsDisplayed()
            device.pressBack()
            rule.waitUntil(5_000) {
                rule.onAllNodesWithTag(FOCUSED_OVERLAY_FRAME_TEST_TAG).fetchSemanticsNodes().isEmpty()
            }
            rule.onNodeWithText(context.getString(R.string.learn_example_message)).assertIsDisplayed()
            device.pressBack()
            rule.waitUntil(5_000) {
                rule.onAllNodesWithTag(LEARN_PRACTICE_SHEET_TAG).fetchSemanticsNodes().isEmpty()
            }
            rule.onNodeWithTag(LEARN_PRACTICE_REPLY_TAG).performScrollTo().assertIsDisplayed()
            device.pressBack()
            rule.waitUntil(5_000) { rule.onAllNodesWithTag("first_run.learn").fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithText("Cedar Wren", substring = true).performScrollTo().assertIsDisplayed()
            rule.runOnIdle { assertFalse(state.firstRunChats.started) }
        } finally {
            rule.runOnUiThread { state.mutationsScope.cancel() }
            context.deleteSharedPreferences(preferencesName)
        }
    }
}
