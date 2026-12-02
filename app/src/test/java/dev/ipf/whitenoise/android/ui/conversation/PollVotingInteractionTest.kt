package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.PollOptionResultFfi
import dev.ipf.marmotkit.PollProjectionFfi
import dev.ipf.marmotkit.PollTypeFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercises real option taps on a received poll, including a delayed or rejected native vote. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class PollVotingInteractionTest {
    @get:Rule val composeRule = createComposeRule()
    private val pendingVote = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Sending")
    private val progressIndicator = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)

    /** Lets the pending effect start before advancing the Compose clock past its delay. */
    private fun showSlowVoteProgress() {
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(350L)
    }

    @Test
    fun receivedPollInAmoledSubmitsNativeIdAndShowsPendingThenConfirmedSelection() {
        val projection = mutableStateOf(poll())
        val submissions = mutableListOf<List<String>>()
        var complete: ((SendAcceptDispositionFfi?) -> Unit)? = null
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                PollVotingCard(
                    projection.value,
                    "account" to "received-poll",
                    canVote = true,
                    submitVote = { ids, done ->
                        submissions += ids
                        complete = done
                    },
                )
            }
        }

        composeRule
            .onNodeWithText("Salad", substring = true)
            .performClick()
            .assertIsSelected()
            .assertIsNotEnabled()
        composeRule.onNode(pendingVote).assertDoesNotExist()
        showSlowVoteProgress()
        composeRule.onNodeWithText("Salad", substring = true).assert(pendingVote)
        composeRule.onNodeWithText("Sending").assertDoesNotExist()
        composeRule.onNode(progressIndicator, useUnmergedTree = true).assertDoesNotExist()
        assertEquals(listOf(listOf("native-b")), submissions)
        composeRule.runOnIdle {
            projection.value =
                poll().copy(
                    localSelection = listOf("native-b"),
                    participants = 1uL,
                    options =
                        listOf(
                            PollOptionResultFfi("native-a", "Soup", 0uL),
                            PollOptionResultFfi("native-b", "Salad", 1uL),
                        ),
                )
        }
        showSlowVoteProgress()
        composeRule.onNode(pendingVote).assertExists()
        composeRule.onNodeWithText("Salad", substring = true).assertIsNotEnabled()
        composeRule.runOnIdle { checkNotNull(complete)(SendAcceptDispositionFfi.PUBLISHED) }
        composeRule.onNode(pendingVote).assertDoesNotExist()
        composeRule.onNodeWithText("Salad", substring = true).assertIsSelected().assertIsEnabled()
        composeRule.onNodeWithText("Soup", substring = true).performClick()
        assertEquals(listOf(listOf("native-b"), listOf("native-a")), submissions)
        composeRule.runOnIdle { checkNotNull(complete)(SendAcceptDispositionFfi.PUBLISHED) }
        showSlowVoteProgress()
        composeRule.onNode(pendingVote).assertDoesNotExist()
    }

    @Test
    fun failedVoteRollsBackAndAnOptionTapRetries() {
        val submissions = mutableListOf<List<String>>()
        var complete: ((SendAcceptDispositionFfi?) -> Unit)? = null
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                PollVotingCard(poll(), "account" to "received-poll", canVote = true, submitVote = { ids, done ->
                    submissions += ids
                    complete = done
                })
            }
        }
        composeRule.onNodeWithText("Salad", substring = true).performClick()
        composeRule.runOnIdle { checkNotNull(complete)(null) }
        composeRule.onNodeWithText("Couldn't submit vote").assertExists()
        composeRule.onNodeWithText("Salad").assertIsEnabled().performClick()
        composeRule.onNodeWithText("Couldn't submit vote").assertDoesNotExist()
        assertEquals(listOf(listOf("native-b"), listOf("native-b")), submissions)
    }

    @Test
    fun queuedVoteStaysPendingUntilNativeProjectionArrives() {
        val projection = mutableStateOf(poll())
        var calls = 0
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                PollVotingCard(projection.value, "account" to "received-poll", canVote = true, submitVote = { _, done ->
                    calls++
                    done(SendAcceptDispositionFfi.ACCEPTED_PENDING)
                })
            }
        }
        composeRule
            .onNodeWithText("Salad", substring = true)
            .performClick()
            .assertIsSelected()
            .assertIsEnabled()
        showSlowVoteProgress()
        composeRule.onNode(pendingVote).assertExists()
        assertEquals(1, calls)
        composeRule.runOnIdle { projection.value = poll().copy(localSelection = listOf("native-b")) }
        composeRule.onNode(pendingVote).assertDoesNotExist()
    }

    @Test
    fun unknownCompletionShowsUnconfirmedWithoutAutomaticallyResending() {
        var calls = 0
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                PollVotingCard(poll(), "account" to "received-poll", canVote = true, submitVote = { _, done ->
                    calls++
                    done(SendAcceptDispositionFfi.COMPLETION_UNKNOWN)
                })
            }
        }
        composeRule
            .onNodeWithText("Salad", substring = true)
            .performClick()
            .assertIsSelected()
            .assertIsEnabled()
        composeRule.onNodeWithText("Delivery not confirmed").assertExists()
        composeRule.onNode(pendingVote).assertDoesNotExist()
        assertEquals(1, calls)
    }

    @Test
    fun losingVoteEligibilityHidesProgressButRetainsInFlightAdmission() {
        val available = mutableStateOf(true)
        val completions = mutableListOf<(SendAcceptDispositionFfi?) -> Unit>()
        composeRule.setContent {
            WhiteNoiseTheme {
                PollVotingCard(
                    poll(),
                    "account" to "received-poll",
                    canVote = available.value,
                    submitVote = { _, done -> completions += done },
                )
            }
        }
        composeRule.onNodeWithText("Salad", substring = true).performClick()
        showSlowVoteProgress()
        composeRule.onNode(pendingVote).assertExists()
        composeRule.runOnIdle { available.value = false }
        composeRule.onNode(pendingVote).assertDoesNotExist()
        composeRule.onNodeWithText("Salad").assertIsNotEnabled()
        composeRule.runOnIdle { available.value = true }
        showSlowVoteProgress()
        composeRule.onNode(pendingVote).assertExists()
        composeRule
            .onNodeWithText("Salad")
            .assertIsNotEnabled()
            .assertIsNotSelected()
        assertEquals(1, completions.size)
        composeRule.runOnIdle { completions.first()(null) }
        composeRule.onNode(pendingVote).assertDoesNotExist()
        composeRule
            .onNodeWithText("Salad")
            .assertIsEnabled()
            .assertIsNotSelected()
            .performClick()
        assertEquals(2, completions.size)
        composeRule.runOnIdle { completions.first()(null) }
        showSlowVoteProgress()
        composeRule.onNode(pendingVote).assertExists()
        composeRule
            .onNodeWithText("Salad", substring = true)
            .assertIsSelected()
            .assertIsNotEnabled()
        composeRule.runOnIdle { completions.last()(SendAcceptDispositionFfi.PUBLISHED) }
        composeRule.onNode(pendingVote).assertDoesNotExist()
    }

    @Test
    fun closedAndUnsendablePollsNeverSubmit() {
        val available = mutableStateOf(false)
        val projection = mutableStateOf(poll())
        val submissions = mutableListOf<List<String>>()
        composeRule.setContent {
            WhiteNoiseTheme {
                PollVotingCard(
                    projection.value,
                    "account" to "received-poll",
                    canVote = available.value,
                    submitVote = { ids, _ ->
                        submissions += ids
                    },
                )
            }
        }
        composeRule.onNodeWithText("Salad").assertIsNotEnabled().performClick()
        assertEquals(emptyList<List<String>>(), submissions)
        composeRule.runOnIdle {
            available.value = true
            projection.value = poll().copy(open = false)
        }
        composeRule.onNodeWithText("Salad").performClick()
        assertEquals(emptyList<List<String>>(), submissions)
    }

    /** A tap uses the current permission after voting becomes available without a new poll projection. */
    @Test
    fun enablingVotingUpdatesTheExistingPollAction() {
        val available = mutableStateOf(false)
        val projection = poll()
        val submissions = mutableListOf<List<String>>()
        composeRule.setContent {
            WhiteNoiseTheme {
                PollVotingCard(
                    projection,
                    "account" to "received-poll",
                    canVote = available.value,
                    submitVote = { ids, _ -> submissions += ids },
                )
            }
        }
        composeRule.onNodeWithText("Salad").assertIsNotEnabled()
        composeRule.runOnIdle { available.value = true }
        composeRule.onNodeWithText("Salad").assertIsEnabled().performClick()
        assertEquals(listOf(listOf("native-b")), submissions)
    }

    /** Withdrawal previews the cleared tally, restores it on failure, and disappears after close. */
    @Test
    fun withdrawalUpdatesTheCardAndAnExplicitRetryCanSucceed() {
        val selected =
            poll().copy(
                localSelection = listOf("native-a"),
                participants = 1uL,
                options =
                    listOf(PollOptionResultFfi("native-a", "Soup", 1uL), PollOptionResultFfi("native-b", "Salad", 0uL)),
            )
        val projection = mutableStateOf(selected)
        val submissions = mutableListOf<List<String>>()
        var complete: ((SendAcceptDispositionFfi?) -> Unit)? = null
        composeRule.setContent {
            WhiteNoiseTheme {
                PollVotingCard(
                    projection.value,
                    "account" to "received-poll",
                    canVote = true,
                    submitVote = { ids, done ->
                        submissions += ids
                        complete = done
                    },
                )
            }
        }

        composeRule.onNodeWithText("Withdraw vote").performClick()
        composeRule.onNodeWithText("Soup", substring = true).assertIsNotSelected()
        composeRule.onNodeWithText("0 participants").assertExists()
        composeRule.onNodeWithText("Withdraw vote").assertIsNotEnabled()
        showSlowVoteProgress()
        composeRule.onNodeWithText("Soup").assert(pendingVote)
        composeRule.onNode(progressIndicator, useUnmergedTree = true).assertExists()
        composeRule.runOnIdle { checkNotNull(complete)(null) }
        composeRule.onNodeWithText("Soup", substring = true).assertIsSelected()
        composeRule.onNodeWithText("Couldn't submit vote").assertExists()
        composeRule.onNodeWithText("Withdraw vote").performClick()
        composeRule.runOnIdle {
            projection.value = poll()
            checkNotNull(complete)(SendAcceptDispositionFfi.PUBLISHED)
        }
        composeRule.onNodeWithText("Withdraw vote").assertDoesNotExist()
        composeRule.runOnIdle { projection.value = selected.copy(open = false) }
        composeRule.onNodeWithText("Withdraw vote").assertDoesNotExist()
        assertEquals(listOf(emptyList<String>(), emptyList()), submissions)
    }

    private fun poll() =
        PollProjectionFfi(
            question = "Lunch?",
            options =
                listOf(
                    PollOptionResultFfi("native-a", "Soup", 0uL),
                    PollOptionResultFfi("native-b", "Salad", 0uL),
                ),
            pollType = PollTypeFfi.SINGLE_CHOICE,
            participants = 0uL,
            localSelection = emptyList(),
            creator = "remote-creator",
            endsAt = null,
            open = true,
        )
}
