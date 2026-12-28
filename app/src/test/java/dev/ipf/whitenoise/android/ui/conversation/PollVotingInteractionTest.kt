package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import dev.ipf.whitenoise.android.state.PollVoteQueue
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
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

    /** A tap submits the native option ID and stays pending until the projection confirms it. */
    @Test
    fun receivedPollInAmoledSubmitsNativeIdAndShowsPendingThenConfirmedSelection() {
        val projection = mutableStateOf(poll())
        val submissions = mutableListOf<List<String>>()
        var complete: ((SendAcceptDispositionFfi?) -> Unit)? = null
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                TestPollVotingCard(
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
            .assertIsEnabled()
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
        composeRule.onNodeWithText("Salad", substring = true).assertIsEnabled()
        composeRule.runOnIdle { checkNotNull(complete)(SendAcceptDispositionFfi.PUBLISHED) }
        composeRule.onNode(pendingVote).assertDoesNotExist()
        composeRule.onNodeWithText("Salad", substring = true).assertIsSelected().assertIsEnabled()
        composeRule.onNodeWithText("Soup", substring = true).performClick()
        assertEquals(listOf(listOf("native-b"), listOf("native-a")), submissions)
        composeRule.runOnIdle { checkNotNull(complete)(SendAcceptDispositionFfi.PUBLISHED) }
        showSlowVoteProgress()
        composeRule.onNode(pendingVote).assertDoesNotExist()
    }

    /** Two taps during a held multiple-choice submission become one complete follow-up selection. */
    @Test
    fun keepsEditingMultipleChoiceWhileAnEarlierVoteIsSending() {
        val projection =
            poll().copy(
                pollType = PollTypeFfi.MULTIPLE_CHOICE,
                options = poll().options + PollOptionResultFfi("native-c", "Bread", 0uL),
            )
        val calls = mutableListOf<List<String>>()
        val completed = mutableListOf<(SendAcceptDispositionFfi?) -> Unit>()
        composeRule.setContent {
            WhiteNoiseTheme {
                TestPollVotingCard(projection, "account" to "received-poll", canVote = true, submitVote = { ids, done ->
                    calls += ids
                    completed += done
                })
            }
        }
        listOf("Soup", "Salad", "Bread").forEach { label ->
            composeRule
                .onNodeWithText(label, substring = true)
                .assertIsEnabled()
                .performClick()
                .assertIsSelected()
        }
        assertEquals(listOf(listOf("native-a")), calls)
        composeRule.runOnIdle { completed.first()(null) }
        composeRule.onNodeWithText("Couldn't submit vote").assertDoesNotExist()
        assertEquals(listOf(listOf("native-a"), listOf("native-a", "native-b", "native-c")), calls)
        composeRule.runOnIdle { completed.last()(SendAcceptDispositionFfi.PUBLISHED) }
        listOf("Soup", "Salad", "Bread").forEach { label ->
            composeRule.onNodeWithText(label, substring = true).assertIsSelected()
        }
    }

    /** Replacing a single choice while a vote is held sends only the final new choice. */
    @Test
    fun keepsEditingSingleChoiceWhileAnEarlierVoteIsSending() {
        val projection = poll().let { it.copy(options = it.options + PollOptionResultFfi("native-c", "Bread", 0uL)) }
        val calls = mutableListOf<List<String>>()
        val completed = mutableListOf<(SendAcceptDispositionFfi?) -> Unit>()
        composeRule.setContent {
            WhiteNoiseTheme {
                TestPollVotingCard(projection, "account" to "received-poll", canVote = true, submitVote = { ids, done ->
                    calls += ids
                    completed += done
                })
            }
        }
        listOf("Soup", "Salad", "Bread").forEach { label ->
            composeRule
                .onNodeWithText(label, substring = true)
                .assertIsEnabled()
                .performClick()
                .assertIsSelected()
        }
        composeRule.onNodeWithText("Salad").assertIsNotSelected()
        assertEquals(listOf(listOf("native-a")), calls)
        composeRule.runOnIdle { completed.first()(SendAcceptDispositionFfi.PUBLISHED) }
        composeRule.onNodeWithText("Bread", substring = true).assertIsSelected()
        assertEquals(listOf(listOf("native-a"), listOf("native-c")), calls)
        composeRule.runOnIdle { completed.last()(SendAcceptDispositionFfi.PUBLISHED) }
        composeRule.onNodeWithText("Bread", substring = true).assertIsSelected()
    }

    /** The first vote reaching the projection late does not undo the follow-up that already replaced it. */
    @Test
    fun earlierVotesProjectionDoesNotRevertThePublishedFollowUp() {
        val projection = mutableStateOf(poll())
        val completed = mutableListOf<(SendAcceptDispositionFfi?) -> Unit>()
        composeRule.setContent {
            WhiteNoiseTheme {
                TestPollVotingCard(
                    projection.value,
                    "account" to "received-poll",
                    canVote = true,
                    submitVote = { _, done -> completed += done },
                )
            }
        }
        composeRule.onNodeWithText("Soup", substring = true).performClick()
        composeRule.onNodeWithText("Salad", substring = true).performClick()
        composeRule.runOnIdle { completed.first()(SendAcceptDispositionFfi.PUBLISHED) }
        composeRule.runOnIdle { completed.last()(SendAcceptDispositionFfi.PUBLISHED) }
        composeRule.runOnIdle { projection.value = poll().copy(localSelection = listOf("native-a")) }
        composeRule.onNodeWithText("Salad", substring = true).assertIsSelected()
        composeRule.onNodeWithText("Soup", substring = true).assertIsNotSelected()

        // Once MDK reports the follow-up, a later choice from a linked device shows straight away.
        composeRule.runOnIdle { projection.value = poll().copy(localSelection = listOf("native-b")) }
        composeRule.runOnIdle { projection.value = poll().copy(localSelection = listOf("native-a")) }
        composeRule.onNodeWithText("Soup", substring = true).assertIsSelected()
    }

    /** A linked device's newer choice replaces this card's preview whatever became of the local vote. */
    @Test
    fun linkedDeviceChoiceReplacesASettledPreview() {
        val options = poll().options + PollOptionResultFfi("native-c", "Bread", 0uL)
        val projection = mutableStateOf(poll().copy(options = options))
        val outcome = mutableStateOf(SendAcceptDispositionFfi.PUBLISHED)
        composeRule.setContent {
            WhiteNoiseTheme {
                TestPollVotingCard(
                    projection.value,
                    "account" to outcome.value.name,
                    canVote = true,
                    submitVote = { _, done -> done(outcome.value) },
                )
            }
        }
        SendAcceptDispositionFfi.entries.forEach { disposition ->
            composeRule.runOnIdle {
                outcome.value = disposition
                projection.value = poll().copy(options = options)
            }
            composeRule.onNodeWithText("Soup", substring = true).performClick().assertIsSelected()
            composeRule.runOnIdle {
                projection.value = projection.value.copy(localSelection = listOf("native-c"), participants = 1uL)
            }
            composeRule.onNodeWithText("Bread", substring = true).assertIsSelected()
            composeRule.onNodeWithText("Soup", substring = true).assertIsNotSelected()
            composeRule.onNodeWithText("Delivery not confirmed").assertDoesNotExist()
        }
    }

    /** Withdrawal stays available while a selection is being sent and then publishes once. */
    @Test
    fun withdrawsWhileAnEarlierVoteIsSending() {
        val calls = mutableListOf<List<String>>()
        val completed = mutableListOf<(SendAcceptDispositionFfi?) -> Unit>()
        composeRule.setContent {
            WhiteNoiseTheme {
                TestPollVotingCard(poll(), "account" to "received-poll", canVote = true, submitVote = { ids, done ->
                    calls += ids
                    completed += done
                })
            }
        }
        composeRule.onNodeWithText("Soup", substring = true).performClick().assertIsSelected()
        composeRule.onNodeWithText("Withdraw vote").assertIsEnabled().performClick()
        composeRule.onNodeWithText("Soup").assertIsNotSelected().assertIsEnabled()
        assertEquals(listOf(listOf("native-a")), calls)
        composeRule.runOnIdle { completed.first()(SendAcceptDispositionFfi.PUBLISHED) }
        composeRule.onNodeWithText("0 participants").assertExists()
        assertEquals(listOf(listOf("native-a"), emptyList()), calls)
        composeRule.runOnIdle { completed.last()(SendAcceptDispositionFfi.PUBLISHED) }
        composeRule.onNodeWithText("Withdraw vote").assertDoesNotExist()
    }

    /** A failed vote shows the confirmed selection again and the next tap sends a new vote. */
    @Test
    fun failedVoteRollsBackAndAnOptionTapRetries() {
        val submissions = mutableListOf<List<String>>()
        var complete: ((SendAcceptDispositionFfi?) -> Unit)? = null
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                TestPollVotingCard(poll(), "account" to "received-poll", canVote = true, submitVote = { ids, done ->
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

    /** An accepted but unpublished vote stays pending until the projection reports it. */
    @Test
    fun queuedVoteStaysPendingUntilNativeProjectionArrives() {
        val projection = mutableStateOf(poll())
        var calls = 0
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                TestPollVotingCard(
                    projection.value,
                    "account" to "received-poll",
                    canVote = true,
                    submitVote = { _, done ->
                        calls++
                        done(SendAcceptDispositionFfi.ACCEPTED_PENDING)
                    },
                )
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

    /** An unknown result is shown as unconfirmed and is not sent again. */
    @Test
    fun unknownCompletionShowsUnconfirmedWithoutAutomaticallyResending() {
        var calls = 0
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                TestPollVotingCard(poll(), "account" to "received-poll", canVote = true, submitVote = { _, done ->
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

    /** Losing the right to vote hides the running vote's progress, and regaining it shows it again. */
    @Test
    fun losingVoteEligibilityHidesProgressButRetainsInFlightAdmission() {
        val available = mutableStateOf(true)
        val completions = mutableListOf<(SendAcceptDispositionFfi?) -> Unit>()
        composeRule.setContent {
            WhiteNoiseTheme {
                TestPollVotingCard(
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
            .onNodeWithText("Salad", substring = true)
            .assertIsEnabled()
            .assertIsSelected()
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
            .assertIsEnabled()
        composeRule.runOnIdle { completions.last()(SendAcceptDispositionFfi.PUBLISHED) }
        composeRule.onNode(pendingVote).assertDoesNotExist()
    }

    /** Taps on a closed poll, or in a chat that cannot send, submit nothing. */
    @Test
    fun closedAndUnsendablePollsNeverSubmit() {
        val available = mutableStateOf(false)
        val projection = mutableStateOf(poll())
        val submissions = mutableListOf<List<String>>()
        composeRule.setContent {
            WhiteNoiseTheme {
                TestPollVotingCard(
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
                TestPollVotingCard(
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
                TestPollVotingCard(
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

    /** Adapts the real vote queue to test-controlled native completion. */
    @Composable
    private fun TestPollVotingCard(
        poll: PollProjectionFfi,
        voteKey: Pair<String?, String>,
        canVote: Boolean,
        submitVote: (List<String>, (SendAcceptDispositionFfi?) -> Unit) -> Unit,
    ) {
        val queue = remember(voteKey) { PollVoteQueue() }
        val scope = rememberCoroutineScope()
        PollVotingCard(
            poll,
            voteKey,
            canVote,
            queue = queue,
            onVote = vote@{ optionId ->
                val previous = queue.shownIntent(poll.localSelection)?.selection ?: poll.localSelection
                val replacement = replacementPollSelection(poll, optionId, previous) ?: return@vote
                if (queue.offer(replacement, poll.localSelection)) {
                    scope.launch {
                        queue.drain { ids ->
                            val completion = CompletableDeferred<SendAcceptDispositionFfi?>()
                            submitVote(ids) { outcome -> completion.complete(outcome) }
                            val outcome = completion.await()
                            if (outcome != null) {
                                Result.success(outcome)
                            } else {
                                Result.failure(IllegalStateException("Rejected vote"))
                            }
                        }
                    }
                }
            },
        )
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
