package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.UnsentPoll
import dev.ipf.whitenoise.android.state.retainedPollVotes
import dev.ipf.whitenoise.android.ui.conversation.messages.messageAction
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The poll dialog as the chat shows it: posting closes it at once, and a poll that was not sent opens again. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
@OptIn(ExperimentalCoroutinesApi::class)
class PollCreateHostTest : PollMessageTestFixtures(Dispatchers.Unconfined) {
    @get:Rule val composeRule = createComposeRule(effectContext = UnconfinedTestDispatcher())
    private var open by mutableStateOf(true)
    private var menuOpen by mutableStateOf(false)

    /** Confirms the fixture account's membership, without which no poll can be sent. */
    @Before fun bindRoster() = runTest { pollController.retryMembers() }

    /** Stops the controller's work after each test. */
    @After fun clearController() = pollController.onCleared()

    /** With the send held behind another action, Post poll closes the dialog and the chat shows the poll, unvotable. */
    @Test
    fun postingClosesTheDialogWhileTheSendIsHeld() {
        val held = holdCommitLock()
        showChat()
        fillIn()
        composeRule.onNodeWithText("Post poll").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("poll.create.form").assertDoesNotExist()
        composeRule.onNodeWithText("Where to?").assertExists()
        composeRule.onNodeWithText("Library").performClick()
        composeRule.waitForIdle()
        assertEquals(1, pollController.timeline.size)
        assertEquals(emptyList<String>(), recordedCalls().map { it.first }.filter { "Poll" in it })
        held.complete(Unit)
    }

    /** The menu of a poll that waits to be sent offers Delete, and none of the actions that need MDK's row. */
    @Test
    fun aWaitingPollCanBeDeletedFromItsMenu() {
        val held = holdCommitLock()
        showChat()
        fillIn()
        composeRule.onNodeWithText("Post poll").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Library").performTouchInput { longClick() }
        composeRule.onNodeWithText("Reply").assertDoesNotExist()
        composeRule.messageAction("Delete").assertExists()
        held.complete(Unit)
    }

    /** A refused poll opens again with everything the user entered, and Cancel then forgets it. */
    @Test
    fun aRefusedPollOpensAgainFilledInUntilItIsCancelled() {
        showChat()
        fillIn()
        // The fixture's MDK gives no receipt and holds no such send, so the poll certainly was not sent.
        composeRule.onNodeWithText("Post poll").performClick()
        composeRule.waitUntil { pollController.retainedPollVotes().unsentPolls.isNotEmpty() }
        composeRule.waitForIdle()
        assertEquals(emptyList<TimelineMessage>(), pollController.timeline)

        composeRule.runOnIdle { open = true }
        listOf("Where to?", "Library", "Cafe").forEach { composeRule.onNodeWithText(it).assertExists() }
        composeRule.onNodeWithText("Multiple choice").assertIsSelected()
        composeRule.onNodeWithText("1 Day").assertIsSelected()
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.waitForIdle()
        assertEquals(emptyList<UnsentPoll>(), pollController.retainedPollVotes().unsentPolls)

        composeRule.runOnIdle { open = true }
        composeRule.onNodeWithText("Where to?").assertDoesNotExist()
        composeRule.onNodeWithText("Multiple choice").assertIsNotSelected()
    }

    /** Several unsent polls open one at a time, oldest first, and Cancel forgets only the one it showed. */
    @Test
    fun unsentPollsOpenOneAtATime() {
        val polls = pollController.retainedPollVotes().unsentPolls
        val second = UnsentPoll("2", PollDraft("Second?"))
        polls += listOf(UnsentPoll("1", PollDraft("First?")), second)
        showChat()
        composeRule.onNodeWithText("First?").assertExists()
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(second), polls)

        composeRule.runOnIdle { open = true }
        composeRule.onNodeWithText("Second?").assertExists()
    }

    /** Posting one of two identical unsent polls keeps the other as it was, also when that dialog's exit was saved. */
    @Test
    fun postingAnUnsentPollKeepsAnIdenticalOneUnedited() {
        val held = holdCommitLock()
        val polls = pollController.retainedPollVotes().unsentPolls
        val draft = PollDraft("Where to?", listOf("Library", "Cafe"))
        val second = UnsentPoll("2", draft)
        polls += listOf(UnsentPoll("1", draft), second)
        var registry by mutableStateOf(SaveableStateRegistry(null) { true })
        showChat { chat ->
            composeRule.setContent { CompositionLocalProvider(LocalSaveableStateRegistry provides registry, chat) }
        }
        composeRule.onNodeWithText("Where to?").performTextReplacement("Edited?")
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithText("Post poll").performClick()
        assertEquals(listOf(second), polls)
        composeRule.onNodeWithTag("poll.create.form").assertExists()
        val savedDuringExit = composeRule.runOnIdle { registry.performSave() }

        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("poll.create.form").assertDoesNotExist()
        assertEquals(listOf(second), polls)
        composeRule.runOnIdle {
            registry = SaveableStateRegistry(savedDuringExit) { true }
            open = true
        }
        composeRule.onNodeWithText("Where to?").assertExists()
        held.complete(Unit)
    }

    /** After a restore, a poll refused meanwhile opens as itself, and the one being written comes next. */
    @Test
    fun aRestoredDialogShowsThePollThatCancelForgets() {
        val restoration = StateRestorationTester(composeRule)
        showChat(restoration::setContent)
        composeRule.onNodeWithText("Question").performTextInput("Being written?")
        val polls = pollController.retainedPollVotes().unsentPolls
        polls += UnsentPoll("1", PollDraft("Refused?"))
        restoration.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithText("Refused?").assertExists()
        composeRule.onNodeWithText("Being written?").assertDoesNotExist()
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.waitForIdle()
        assertEquals(emptyList<UnsentPoll>(), polls)

        composeRule.runOnIdle { open = true }
        composeRule.onNodeWithText("Being written?").assertExists()
    }

    /** Shows the chat's rows with the poll dialog over them while [open]. */
    private fun showChat(setContent: (@Composable () -> Unit) -> Unit = composeRule::setContent) {
        setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Column {
                    pollController.timeline.forEach { RealPollMessage(it, menuOpen) { open -> menuOpen = open } }
                }
                if (open) PollCreateHost(pollController, onClose = { open = false })
            }
        }
    }

    /** Enters a two-option multiple-choice poll that closes after a day. */
    private fun fillIn() {
        composeRule.onNodeWithText("Question").performTextInput("Where to?")
        composeRule.onNodeWithText("Option 1").performTextInput("Library")
        composeRule.onNodeWithText("Option 2").performTextInput("Cafe")
        composeRule.onNodeWithText("Multiple choice").performClick()
        composeRule.onNodeWithText("1 Day").performClick()
    }

    /** Holds the group's commit lock, as a reaction waiting for a relay does, until the result completes. */
    private fun holdCommitLock(): CompletableDeferred<Unit> {
        val held = CompletableDeferred<Unit>()
        CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
            pollState.withGroupCommitLock("personal", pollController.group.groupIdHex) { held.await() }
        }
        return held
    }
}
