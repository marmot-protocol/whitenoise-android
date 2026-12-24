package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.PollTypeFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.TARGET_REF
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.appState
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.controller
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.native
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.summary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The Android poll boundary uses the pinned account and serializes with other group sends. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class PollConversationActionsTest {
    /** A vote waits for another commit on the same group, then reaches MDK once with the pinned native ids. */
    @Test
    fun voteWaitsForOtherGroupMutationAndUsesPinnedNativeIds() =
        runTest {
            val entered = CountDownLatch(1)
            // Written on the native call's thread and read here, so the list is copy-on-write.
            val calls = CopyOnWriteArrayList<List<Any?>>()
            val native =
                native { name, args ->
                    assertEquals("castPollVote", name)
                    calls += args.take(4)
                    entered.countDown()
                    summary()
                }
            val state = appState(native)
            val controller = controller(state)
            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val otherMutation =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    state.withGroupCommitLock(TARGET_REF, GROUP_ID) {
                        held.complete(Unit)
                        release.await()
                    }
                }
            held.await()
            val vote =
                async(start = CoroutineStart.UNDISPATCHED) {
                    controller.submitPollSelection(MESSAGE_ID, listOf("native-option"), endsAt = null)
                }
            assertFalse(entered.await(150, TimeUnit.MILLISECONDS))
            release.complete(Unit)
            otherMutation.join()
            assertEquals(SendAcceptDispositionFfi.PUBLISHED, vote.await().getOrThrow())
            assertEquals(listOf(listOf(TARGET_REF, GROUP_ID, MESSAGE_ID, listOf("native-option"))), calls)
            val logs = ShadowLog.getLogsForTag("WNPolls").joinToString { it.msg }
            assertTrue(logs.contains("outcome=PUBLISHED"))
            listOf(TARGET_REF, GROUP_ID, MESSAGE_ID, "native-option").forEach { assertFalse(logs.contains(it)) }
        }

    /** An empty selection calls MDK's withdrawal operation with the same pinned poll identity. */
    @Test
    fun withdrawalCallsNativeWithoutAnEmptyBallot() =
        runTest {
            val state =
                appState(
                    native { name, args ->
                        assertEquals("withdrawPollVote", name)
                        assertEquals(listOf(TARGET_REF, GROUP_ID, MESSAGE_ID), args.take(3))
                        summary()
                    },
                )
            assertEquals(
                SendAcceptDispositionFfi.PUBLISHED,
                controller(state).submitPollSelection(MESSAGE_ID, emptyList(), endsAt = null).getOrThrow(),
            )
        }

    /** A private key in the question or in any option stops the poll before MDK and tells the person why. */
    @Test
    fun pollWithAPrivateKeyInTheQuestionOrAnOptionIsNeverSent() =
        runTest {
            val nsec = "nsec1" + "q".repeat(58)
            val ncryptsec = "ncryptsec1" + "q".repeat(152)
            val drafts =
                listOf(
                    "Is $nsec mine?" to listOf("Yes", "No"),
                    "Which one?" to listOf("Soup", "nostr:$nsec"),
                    "Which one?" to listOf(ncryptsec, "Salad"),
                )
            for ((question, options) in drafts) {
                val state = appState(native { name, _ -> error("$name must not run") })
                val controller = controller(state)
                val sent =
                    controller.createPoll(
                        question,
                        options,
                        PollTypeFfi.SINGLE_CHOICE,
                        null,
                        controller.snapshotReply(),
                    )
                assertFalse(sent)
                assertEquals(AppText.Resource(R.string.send_private_key_blocked), state.toast?.title)
            }
        }

    /** Public keys, links and long hashes are ordinary poll text. */
    @Test
    fun pollWithPublicKeysLinksAndHashesStillSends() =
        runTest {
            val sent = CopyOnWriteArrayList<Any?>()
            val state =
                appState(
                    native { name, args ->
                        assertEquals("createTaggedPoll", name)
                        sent += args[2]
                        sent += args[3]
                        summary()
                    },
                )
            val controller = controller(state)
            val question = "Follow npub1" + "q".repeat(58) + "?"
            val options = listOf("https://example.com/nsec1", "0a".repeat(32))
            val accepted =
                controller.createPoll(question, options, PollTypeFfi.SINGLE_CHOICE, null, controller.snapshotReply())
            assertTrue(accepted)
            assertEquals(listOf<Any?>(question, options), sent.toList())
            assertNull(state.toast)
        }

    /** Creating a poll waits for another commit on the same group before it reaches MDK. */
    @Test
    fun pollCreationAlsoWaitsForTheGroupMutationLock() =
        runTest {
            val entered = CountDownLatch(1)
            val state =
                appState(
                    native { name, _ ->
                        assertEquals("createTaggedPoll", name)
                        entered.countDown()
                        summary()
                    },
                )
            val controller = controller(state)
            val release = CompletableDeferred<Unit>()
            val otherMutation =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    state.withGroupCommitLock(TARGET_REF, GROUP_ID) { release.await() }
                }
            val creation =
                async(start = CoroutineStart.UNDISPATCHED) {
                    controller.createPoll(
                        "Lunch?",
                        listOf("Soup", "Salad"),
                        PollTypeFfi.SINGLE_CHOICE,
                        null,
                        controller.snapshotReply(),
                    )
                }
            assertFalse(entered.await(150, TimeUnit.MILLISECONDS))
            release.complete(Unit)
            otherMutation.join()
            assertTrue(creation.await())
        }

    /** A native error leaves the poll available for a later explicit vote. */
    @Test
    fun nativeFailureAllowsANewVote() =
        runTest {
            var attempt = 0
            val state =
                appState(
                    native { name, _ ->
                        assertEquals("castPollVote", name)
                        attempt++
                        if (attempt == 1) error("native vote rejected")
                        summary()
                    },
                )
            val controller = controller(state)
            assertTrue(controller.submitPollSelection(MESSAGE_ID, listOf("native-option"), endsAt = null).isFailure)
            assertEquals(
                SendAcceptDispositionFfi.PUBLISHED,
                controller.submitPollSelection(MESSAGE_ID, listOf("native-option"), endsAt = null).getOrThrow(),
            )
            assertEquals(2, attempt)
        }

    /** Vote rejection reports only a safe reason. */
    @Test
    fun nativeVoteRejectionHasSafeSupportAttributionWithoutAnAutomaticRetry() =
        runTest {
            var attempts = 0
            val state =
                appState(
                    native { name, _ ->
                        assertEquals("castPollVote", name)
                        attempts++
                        throw MarmotKitException.Runtime(
                            "invalid app message payload: poll is closed at the response event timestamp",
                        )
                    },
                )
            val controller = controller(state)
            val result = controller.submitPollSelection(MESSAGE_ID, listOf("native-option"), endsAt = null)
            controller.presentPollVoteFailure(checkNotNull(result.exceptionOrNull()))
            assertEquals(1, attempts)
            val report = requireNotNull(state.toast?.diagnosticReport)
            assertTrue(report.contains("marmot=Runtime"))
            assertTrue(report.contains("detail=poll_vote_reason=POLL_RESPONSE_TIME_REJECTED"))
            assertFalse(report.contains("poll is closed at the response event timestamp"))
            val logs = ShadowLog.getLogsForTag("WNPolls").joinToString { it.msg }
            listOf(TARGET_REF, GROUP_ID, MESSAGE_ID, "native-option").forEach {
                assertFalse(report.contains(it))
                assertFalse(logs.contains(it))
            }
        }

    /** Cancelled submissions propagate and do not retry. */
    @Test
    fun cancelledVoteDoesNotProduceAFailureReportOrRetry() =
        runTest {
            val cancellation = CancellationException("vote cancelled")
            var attempts = 0
            val state =
                appState(
                    native { name, _ ->
                        if (name == "castPollVote") attempts++
                        throw cancellation
                    },
                )
            val failure =
                runCatching {
                    controller(state).submitPollSelection(MESSAGE_ID, listOf("native-option"), endsAt = null)
                }
            assertTrue(failure.exceptionOrNull() is CancellationException)
            assertEquals(cancellation.message, failure.exceptionOrNull()?.message)
            assertNull(state.toast)
            assertEquals(1, attempts)
        }

    /** The caller sees the native publication disposition unchanged. */
    @Test
    fun preservesPendingAndUnknownNativeOutcomes() =
        runTest {
            val dispositions =
                listOf(SendAcceptDispositionFfi.ACCEPTED_PENDING, SendAcceptDispositionFfi.COMPLETION_UNKNOWN)
            for (disposition in dispositions) {
                val controller = controller(appState(native { _, _ -> summary(disposition) }))
                val result = controller.submitPollSelection(MESSAGE_ID, listOf("native-option"), endsAt = null)
                assertEquals(disposition, result.getOrThrow())
            }
        }

    /** A later single-choice vote survives closing the original chat, even if the earlier vote is rejected. */
    @Test
    fun newestVoteSurvivesReplacingTheConversationController() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val selections = CopyOnWriteArrayList<Any?>()
            val state =
                appState(
                    native { name, args ->
                        assertEquals("castPollVote", name)
                        selections += args[3]
                        if (selections.size == 1) {
                            entered.complete(Unit)
                            check(release.await(5, TimeUnit.SECONDS))
                            error("Rejected earlier vote")
                        }
                        summary()
                    },
                )
            val origin = controller(state)
            val queue = PollVoteQueue()
            assertTrue(queue.offer(listOf("first"), emptyList()))
            val drain = async { origin.drainVotes(queue) }
            try {
                entered.await()
                assertFalse(queue.offer(listOf("second"), emptyList()))
                assertFalse(queue.offer(listOf("last"), emptyList()))
                origin.onCleared()
                val replacement = controller(state)
                state.attachConversationController(replacement)
                assertSame(queue, replacement.retainedPollVotes()[MESSAGE_ID])
                assertEquals(listOf("last"), queue.intent?.selection)
                assertEquals(listOf(listOf("first")), selections)
            } finally {
                release.countDown()
            }
            assertNull(drain.await())
            assertEquals(listOf(listOf("first"), listOf("last")), selections)
            assertNull("A settled vote leaves nothing for a later card", origin.retainedPollVotes()[MESSAGE_ID])
            assertFalse(origin.retainedPollVotes().isRunning())
        }

    /** A normal account switch preserves a running vote, and wiping that account clears its captured queue. */
    @Test
    fun wipingInactiveAccountDropsQueuedVoteWhileFirstVoteIsHeld() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val selections = CopyOnWriteArrayList<Any?>()
            val state =
                appState(
                    native { name, args ->
                        if (name == "castPollVote") {
                            selections += args[3]
                            if (selections.size == 1) {
                                entered.complete(Unit)
                                check(release.await(5, TimeUnit.SECONDS))
                            }
                        }
                        summary()
                    },
                )
            val origin = controller(state)
            val queue = PollVoteQueue()
            assertTrue(queue.offer(listOf("first"), emptyList()))
            val drain = async { origin.drainVotes(queue) }
            entered.await()
            try {
                assertFalse(queue.offer(listOf("second"), emptyList()))
                origin.onCleared()
                state.endMediaSessionSends(endedAccount = null)
                assertSame(queue, origin.retainedPollVotes()[MESSAGE_ID])
                assertEquals(listOf("second"), queue.intent?.selection)

                state.endAccountMediaSends(TARGET_REF)
                assertNull(queue.intent)
                assertNull(origin.retainedPollVotes()[MESSAGE_ID])
            } finally {
                release.countDown()
            }
            assertNull(drain.await())
            assertEquals(listOf(listOf("first")), selections)
        }

    /** The native boundary does not publish a queued withdrawal if the poll closed during the first vote. */
    @Test
    fun deadlineBetweenVotesClearsTheQueuedWithdrawal() =
        runTest {
            var now = 20_000L
            val voteCalls = CopyOnWriteArrayList<String>()
            val state =
                appState(
                    native { name, _ ->
                        if (name == "castPollVote" || name == "withdrawPollVote") {
                            voteCalls += name
                        }
                        summary()
                    },
                )
            val controller = controller(state, clockMillis = { now })
            val queue = PollVoteQueue()
            assertTrue(queue.offer(listOf("first"), emptyList()))
            val failure =
                queue.drain { selection ->
                    controller.submitPollSelection(MESSAGE_ID, selection, endsAt = 20uL).also {
                        if (selection.isNotEmpty()) {
                            assertFalse(queue.offer(emptyList(), emptyList()))
                            now = 21_000L
                        }
                    }
                }
            assertNull(failure)
            assertEquals(listOf("castPollVote"), voteCalls)
            assertNull(queue.intent)
            assertEquals(PollVoteStatus.IDLE, queue.status)
        }

    /** Losing permission to send after a tap leaves the vote unsent, without a failure notice. */
    @Test
    fun permissionLostBeforeTheCommitSendsNothing() =
        runTest {
            val state = appState(native { name, _ -> error("Unexpected native call $name") })
            val controller = controller(state)
            controller.group = controller.group.copy(pendingConfirmation = true)
            assertNull(controller.submitPollSelection(MESSAGE_ID, listOf("first"), endsAt = null).getOrThrow())
            assertNull(state.toast)
        }

    /** Returning to an uncertain in-flight selection uses its outcome without sending the same vote twice. */
    @Test
    fun unknownResultNeverResendsAnIdenticalLatestSelection() =
        runTest {
            val queue = PollVoteQueue()
            assertTrue(queue.offer(listOf("first"), emptyList()))
            val calls = mutableListOf<List<String>>()
            queue.drain { selection ->
                calls += selection
                assertFalse(queue.offer(listOf("other"), emptyList()))
                assertFalse(queue.offer(listOf("first"), emptyList()))
                Result.success(SendAcceptDispositionFfi.COMPLETION_UNKNOWN)
            }
            assertEquals(listOf(listOf("first")), calls)
            assertEquals(PollVoteStatus.UNCONFIRMED, queue.status)
        }

    /** A superseded vote skipped at the lock leaves the earlier unknown outcome available to settle. */
    @Test
    fun skippedFollowUpDoesNotReplayTheEarlierUnknownVote() =
        runTest {
            val queue = PollVoteQueue()
            assertTrue(queue.offer(listOf("first"), emptyList()))
            val calls = mutableListOf<String>()
            queue.drain { selection ->
                calls += selection.single()
                if (selection == listOf("first")) {
                    assertFalse(queue.offer(listOf("superseded"), emptyList()))
                    Result.success(SendAcceptDispositionFfi.COMPLETION_UNKNOWN)
                } else {
                    assertFalse(queue.offer(listOf("first"), emptyList()))
                    Result.success(null)
                }
            }
            assertEquals(listOf("first", "superseded"), calls)
            assertEquals(PollVoteStatus.UNCONFIRMED, queue.status)
        }

    /** Runs [queue] the way a tap does, against this controller's shared running votes. */
    private suspend fun ConversationController.drainVotes(queue: PollVoteQueue): Throwable? =
        retainedPollVotes().drain(MESSAGE_ID, queue) { selection ->
            submitPollSelection(MESSAGE_ID, selection, endsAt = null)
        }
}
