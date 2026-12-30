package dev.ipf.whitenoise.android.ui.conversation

import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Taps the production poll row while the real mutation scope holds its first native vote. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class PollVoteContinuityTest : PollMessageTestFixtures() {
    @get:Rule val composeRule = createComposeRule()
    private val releaseFirstVote = CountDownLatch(1)
    private val mounted = mutableStateOf(true)
    private val shown = mutableStateOf(pollMessage())

    /** Voting needs the verified roster. */
    @Before fun bindRoster() = runTest { pollController.retryMembers() }

    /** Never leaves the native thread waiting after a failed assertion. */
    @After fun releaseNativeVote() {
        releaseFirstVote.countDown()
        pollController.onCleared()
    }

    /** A row that returns during the first vote still shows the newest choice, which follows once. */
    @Test
    fun newestChoiceStaysVisibleAndFollowsAfterTheRowIsDisposed() {
        voteTwiceWhileTheFirstIsHeld()
        composeRule.runOnIdle { mounted.value = false }
        composeRule.waitForIdle()
        composeRule.runOnIdle { mounted.value = true }
        composeRule.onNodeWithText("Salad", substring = true).assertIsSelected()
        composeRule.onNodeWithText("Soup", substring = true).assertIsNotSelected()
        assertEquals(listOf(listOf("a")), castSelections())

        releaseFirstVote.countDown()
        awaitVoteOutcomes(2)
        assertEquals(listOf(listOf("a"), listOf("b")), castSelections())
        composeRule.onNodeWithText("Salad", substring = true).assertIsSelected()
    }

    /** A row that returns after the vote settled shows a linked device's choice, even the one held before the vote. */
    @Test
    fun returningRowShowsTheLinkedDevicesSelection() {
        shown.value = pollMessage().selecting("b")
        voteAndLeaveWhileHeld("Soup")
        releaseFirstVote.countDown()
        awaitVoteOutcomes(1)

        composeRule.runOnIdle { mounted.value = true }
        composeRule.onNodeWithText("Salad", substring = true).assertIsSelected()
        composeRule.onNodeWithText("Soup", substring = true).assertIsNotSelected()
        assertEquals(listOf(listOf("a")), castSelections())
    }

    /** Leaving the row does not hide that its newest vote was rejected. */
    @Test
    fun rejectionAfterLeavingStillReportsTheFailure() {
        voteAndLeaveWhileHeld("Soup") { error("Rejected vote") }
        composeRule.runOnIdle { assertNull(pollState.toast) }
        releaseFirstVote.countDown()
        awaitVoteOutcomes(1)
        composeRule.runOnIdle { assertNotNull(pollState.toast) }
        assertEquals(listOf(listOf("a")), castSelections())
    }

    /** A second choice still waiting when the poll closes is never sent and brings no failure notice. */
    @Test
    fun deadlineDuringTheFirstVoteDropsTheSecondChoice() {
        // The card reads the system clock; the send check reads the controller's.
        val deadlineMillis = System.currentTimeMillis() + 3_600_000L
        shown.value = pollMessage().closingAt((deadlineMillis / 1_000L).toULong())
        voteTwiceWhileTheFirstIsHeld()
        composeRule.runOnIdle { pollClockMillis = deadlineMillis + 60_000L }
        releaseFirstVote.countDown()
        awaitVoteOutcomes(2)
        assertEquals(listOf(listOf("a")), castSelections())
        composeRule.runOnIdle { assertNull(pollState.toast) }
    }

    /** Sends Soup, then replaces it with Salad before the first native call returns. */
    private fun voteTwiceWhileTheFirstIsHeld() {
        renderHeldPoll()
        composeRule.onNodeWithText("Soup").performClick()
        awaitFirstNativeVote()
        composeRule.onNodeWithText("Salad", substring = true).performClick().assertIsSelected()
    }

    /** Taps [option] and disposes its row while the native call is held; [afterHold] can then reject it. */
    private fun voteAndLeaveWhileHeld(
        option: String,
        afterHold: () -> Unit = {},
    ) {
        renderHeldPoll(afterHold)
        composeRule.onNodeWithText(option).performClick()
        awaitFirstNativeVote()
        composeRule.runOnIdle { mounted.value = false }
        composeRule.waitForIdle()
    }

    /** Renders the retained poll with a native vote that waits for the test. */
    private fun renderHeldPoll(afterHold: () -> Unit = {}) {
        beforeVoteReturn = {
            check(releaseFirstVote.await(10, TimeUnit.SECONDS))
            afterHold()
        }
        retain(shown.value)
        composeRule.setContent {
            WhiteNoiseTheme { if (mounted.value) RealPollMessage(shown.value, menuOpen = false) {} }
        }
    }

    /** Waits until the first vote has reached the native client. */
    private fun awaitFirstNativeVote() = composeRule.waitUntil(5_000L) { castSelections().isNotEmpty() }

    /** Runs the native thread's posted completions until [count] votes have reported their outcome. */
    private fun awaitVoteOutcomes(count: Int) {
        composeRule.waitUntil(5_000L) {
            shadowOf(Looper.getMainLooper()).idle()
            ShadowLog.getLogsForTag("WNPolls").count { "event=vote_result" in it.msg } == count
        }
        composeRule.waitForIdle()
    }

    /** The selections cast so far, oldest first. */
    private fun castSelections() = recordedCalls().filter { it.first == "castPollVote" }.map { it.second[3] }

    /** The same poll with MDK's own selection set to [optionId]. */
    private fun TimelineMessage.selecting(optionId: String): TimelineMessage {
        val projection = checkNotNull(projected)
        val poll = checkNotNull(projection.poll).copy(localSelection = listOf(optionId), participants = 1uL)
        return copy(projected = projection.copy(poll = poll))
    }

    /** The same poll with a deadline of [endsAt] in epoch seconds. */
    private fun TimelineMessage.closingAt(endsAt: ULong): TimelineMessage {
        val projection = checkNotNull(projected)
        return copy(projected = projection.copy(poll = checkNotNull(projection.poll).copy(endsAt = endsAt)))
    }
}
