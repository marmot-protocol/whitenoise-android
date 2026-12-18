package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.FOCUSED_ACTION_MENU_SCROLL_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.FOCUSED_OVERLAY_FRAME_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.FOCUSED_REACTION_RAIL_TEST_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The practice menu must work before sign-in, with no account, controller or conversation. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class LearnMessageDemoTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun incomingTextUsesTheChatMenuAndOpensTheLocalForwardEmptyState() {
        render()
        val neighbor = rule.onNodeWithText("I’ll save us a table.")
        val restingBounds = neighbor.fetchSemanticsNode().boundsInRoot
        openMenu("See you tomorrow!")
        assertEquals(restingBounds, neighbor.fetchSemanticsNode().boundsInRoot)
        val rail = rule.onNodeWithTag(FOCUSED_REACTION_RAIL_TEST_TAG).fetchSemanticsNode().boundsInRoot
        val preview = rule.onNodeWithTag("message-actions-preview").fetchSemanticsNode().boundsInRoot
        val actions = rule.onNodeWithTag(FOCUSED_ACTION_MENU_SCROLL_TEST_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue("the reactions sit above the lifted message", rail.bottom <= preview.top)
        assertTrue("the commands sit below it", preview.bottom <= actions.top)
        listOf("Reply", "Copy", "Forward", "More actions").forEach { rule.onNodeWithText(it).assertIsDisplayed() }
        rule.onNodeWithText("Edit").assertDoesNotExist()
        rule.onNodeWithText("Info").assertDoesNotExist()
        rule.onNodeWithText("More actions").performClick()
        listOf("Select text", "Select", "Info", "Delete").forEach { rule.onNodeWithText(it).assertExists() }
        rule.onNodeWithText("Forward").performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithTag(FOCUSED_OVERLAY_FRAME_TEST_TAG).assertDoesNotExist()
        rule.onNodeWithText("No other chats to forward to.").assertIsDisplayed()
    }

    @Test
    fun editingAndRemovingAnExampleOnlyChangeTheLocalRow() {
        val restoration = render()
        openMenu("Coffee at ten?")
        rule.onNodeWithText("Edit").performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNode(hasSetTextAction()).performTextReplacement("Coffee at noon?")
        rule.onNodeWithText("Save").performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("Coffee at noon?").performTouchInput { swipeRight() }
        rule.mainClock.advanceTimeBy(900)
        restoration.emulateSavedInstanceStateRestore()
        rule.onAllNodesWithText("Coffee at noon?").assertCountEquals(2)
        rule.onAllNodesWithText("Coffee at noon?").onFirst().performTouchInput { longClick() }
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("More actions").performClick()
        rule.onNodeWithText("Delete").performScrollTo().performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("Delete for me").performClick()
        rule.mainClock.advanceTimeBy(600)
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithText("Coffee at noon?").assertDoesNotExist()
        rule.onNodeWithText("Coffee at ten?").assertDoesNotExist()
        rule.onNodeWithText("See you tomorrow!").assertIsDisplayed()
        rule.onNodeWithText("I’ll save us a table.").assertIsDisplayed()
        rule.onNodeWithText("Reset").performClick()
        rule.onNodeWithText("Coffee at noon?").assertIsDisplayed()
    }

    @Test
    fun editedReplySurvivesRecreationOnTheFirstTourCard() {
        val restoration = StateRestorationTester(rule)
        restoration.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                LearnWhiteNoiseScreen(onBack = {})
            }
        }

        fun advanceToPractice() {
            repeat(3) {
                rule.onNodeWithTag(LEARN_NEXT_BUTTON_TAG).performClick()
                rule.mainClock.advanceTimeBy(900)
            }
            rule.onNodeWithTag(LEARN_PRACTICE_REPLY_TAG).performClick()
            rule.mainClock.advanceTimeBy(900)
        }

        advanceToPractice()
        openMenu("Coffee at ten?")
        rule.onNodeWithText("Edit").performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNode(hasSetTextAction()).performTextReplacement("Coffee at noon?")
        rule.onNodeWithText("Save").performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("Coffee at noon?").performTouchInput { swipeRight() }
        rule.mainClock.advanceTimeBy(900)
        rule.onAllNodesWithText("Coffee at noon?").assertCountEquals(2)
        rule.onNodeWithContentDescription("Close").performClick()
        rule.mainClock.advanceTimeBy(900)
        rule.onAllNodesWithText("Coffee at noon?").assertCountEquals(0)
        repeat(3) {
            rule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
            rule.mainClock.advanceTimeBy(900)
        }
        rule.onNodeWithText("Private messaging, made simple").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        advanceToPractice()
        rule.onAllNodesWithText("Coffee at noon?").assertCountEquals(2)
    }

    @Test
    fun repeatingReplyBringsTheSamePreviewBackIntoView() {
        render(height = 140.dp)
        repeat(2) { attempt ->
            rule.onAllNodesWithText("Coffee at ten?").onFirst().performScrollTo()
            if (attempt > 0) rule.onNodeWithText("You").assertIsNotDisplayed()
            rule.onAllNodesWithText("Coffee at ten?").onFirst().performTouchInput { swipeRight() }
            rule.mainClock.advanceTimeBy(900)
            rule.onNodeWithText("You").assertIsDisplayed()
        }
    }

    private fun render(height: Dp = 600.dp): StateRestorationTester {
        val restoration = StateRestorationTester(rule)
        restoration.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                Column(Modifier.height(height).verticalScroll(rememberScrollState())) { LearnMessageDemo() }
            }
        }
        return restoration
    }

    private fun openMenu(text: String) {
        rule.onNodeWithText(text).performTouchInput { longClick() }
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithTag(FOCUSED_OVERLAY_FRAME_TEST_TAG).assertIsDisplayed()
    }
}
