package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.whitenoise.android.state.ProfileGroupContext
import dev.ipf.whitenoise.android.state.ProfileGroupLastMessageResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test

/** The profile's latest-message lookup is owned by one presentation and never lands on the next (#4892). */
class ProfileGroupLastMessageControllerTest {
    /** Checks that the lookup result carries the original posting time into the row state. */
    @Test
    fun publishesTheNewestMessage() =
        runTest {
            var calls = 0
            val controller =
                controller { _, _ ->
                    calls++
                    found("m1", "hello")
                }

            controller.start(backgroundScope, CONTEXT)
            runCurrent()

            assertEquals(ProfileGroupLastMessageUiState.Found("m1", "hello", 1_700_000_000uL), controller.state)
            // A message that never expires settles the row: there is nothing left to wait for.
            assertEquals(1, calls)
        }

    /** Reaching the start of stored history is a settled answer, never a retry prompt. */
    @Test
    fun exhaustionIsSettled() =
        runTest {
            val controller = controller { _, _ -> ProfileGroupLastMessageResult.Exhausted }

            controller.start(backgroundScope, CONTEXT)
            runCurrent()

            assertEquals(ProfileGroupLastMessageUiState.Exhausted, controller.state)
        }

    /** Keeps retry in the original group presentation after the first read fails. */
    @Test
    fun anUnavailableReadRetries() =
        runTest {
            var calls = 0
            val controller =
                controller { _, _ ->
                    calls++
                    if (calls == 1) ProfileGroupLastMessageResult.Unavailable else found("m1", "hello")
                }

            controller.start(backgroundScope, CONTEXT)
            runCurrent()
            assertEquals(ProfileGroupLastMessageUiState.Unavailable, controller.state)

            controller.retry()
            runCurrent()

            assertEquals(ProfileGroupLastMessageUiState.Found("m1", "hello", 1_700_000_000uL), controller.state)
            assertEquals(2, calls)
        }

    /** A scan that outlived its replacement must not publish over the newer profile's answer. */
    @Test
    fun aReplacedReadCannotOverwriteTheNewerAnswer() =
        runTest {
            val gate = CompletableDeferred<ProfileGroupLastMessageResult>()
            var calls = 0
            val controller =
                controller { _, _ ->
                    calls++
                    if (calls == 1) {
                        withContext(NonCancellable) { gate.await() }
                    } else {
                        found("newer", "newer")
                    }
                }

            controller.start(backgroundScope, CONTEXT)
            runCurrent()
            controller.start(backgroundScope, CONTEXT)
            runCurrent()

            gate.complete(found("older", "older"))
            runCurrent()

            assertEquals(ProfileGroupLastMessageUiState.Found("newer", "newer", 1_700_000_000uL), controller.state)
        }

    /** Dismissing the sheet cancels the read, and its late answer is not shown anywhere. */
    @Test
    fun closingDropsAnAnswerStillInFlight() =
        runTest {
            val gate = CompletableDeferred<ProfileGroupLastMessageResult>()
            val controller = controller { _, _ -> withContext(NonCancellable) { gate.await() } }

            controller.start(backgroundScope, CONTEXT)
            runCurrent()
            controller.close()

            gate.complete(found("late", "late"))
            runCurrent()

            assertEquals(ProfileGroupLastMessageUiState.Loading, controller.state)
        }

    /** An account change makes the presentation owner unavailable, so the answer is dropped. */
    @Test
    fun anAccountChangeDropsTheAnswer() =
        runTest {
            val gate = CompletableDeferred<ProfileGroupLastMessageResult>()
            var current = true
            val controller =
                controller(canApply = { current }) { _, _ ->
                    withContext(NonCancellable) { gate.await() }
                }

            controller.start(backgroundScope, CONTEXT)
            runCurrent()
            current = false

            gate.complete(found("late", "late"))
            runCurrent()

            assertEquals(ProfileGroupLastMessageUiState.Loading, controller.state)
        }

    /** A message that disappears while the sheet stays open is replaced by the previous eligible one. */
    @Test
    fun anExpiringMessageIsReplacedAfterItsDeadline() =
        runTest {
            var calls = 0
            val controller =
                ProfileGroupLastMessageController(
                    find = { _, now ->
                        calls++
                        if (calls == 1) {
                            found("expiring", "hello", expiresAtMillis = now + DEADLINE_MILLIS)
                        } else {
                            ProfileGroupLastMessageResult.Exhausted
                        }
                    },
                    canApply = { true },
                    nowMillis = { testScheduler.currentTime },
                )

            controller.start(backgroundScope, CONTEXT)
            runCurrent()
            assertEquals(ProfileGroupLastMessageUiState.Found("expiring", "hello", 1_700_000_000uL), controller.state)

            advanceTimeBy(DEADLINE_MILLIS - 1)
            runCurrent()
            assertEquals(ProfileGroupLastMessageUiState.Found("expiring", "hello", 1_700_000_000uL), controller.state)

            advanceTimeBy(1)
            runCurrent()

            assertEquals(ProfileGroupLastMessageUiState.Exhausted, controller.state)
            assertEquals(2, calls)
        }

    /** A deadline that passed while the scan ran still reads again instead of spinning on the old row. */
    @Test
    fun anAlreadyPastDeadlineReadsAgainInsteadOfSpinning() =
        runTest {
            var calls = 0
            val controller =
                ProfileGroupLastMessageController(
                    find = { _, now ->
                        calls++
                        if (calls == 1) {
                            found("past", "past", expiresAtMillis = now - 1)
                        } else {
                            ProfileGroupLastMessageResult.Exhausted
                        }
                    },
                    canApply = { true },
                    nowMillis = { testScheduler.currentTime },
                )

            controller.start(backgroundScope, CONTEXT)
            runCurrent()
            advanceTimeBy(1)
            runCurrent()

            assertEquals(ProfileGroupLastMessageUiState.Exhausted, controller.state)
            assertEquals(2, calls)
        }

    /** A slow refresh after expiry must not leave the expired message visible or tappable. */
    @Test
    fun expiryInvalidatesTheShownResultWhileTheRefreshIsStillRunning() =
        runTest {
            var calls = 0
            val gate = CompletableDeferred<ProfileGroupLastMessageResult>()
            val controller =
                ProfileGroupLastMessageController(
                    find = { _, now ->
                        calls++
                        if (calls == 1) {
                            found("expiring", "hello", expiresAtMillis = now + DEADLINE_MILLIS)
                        } else {
                            gate.await()
                        }
                    },
                    canApply = { true },
                    nowMillis = { testScheduler.currentTime },
                )

            controller.start(backgroundScope, CONTEXT)
            runCurrent()
            assertEquals(ProfileGroupLastMessageUiState.Found("expiring", "hello", 1_700_000_000uL), controller.state)

            advanceTimeBy(DEADLINE_MILLIS)
            runCurrent()
            // The deadline passed and the refresh is still running: the expired result is gone.
            assertEquals(ProfileGroupLastMessageUiState.Loading, controller.state)
            assertEquals(2, calls)

            gate.complete(ProfileGroupLastMessageResult.Exhausted)
            runCurrent()
            assertEquals(ProfileGroupLastMessageUiState.Exhausted, controller.state)
        }

    /** A result whose deadline passes while its scan runs is rejected instead of briefly shown. */
    @Test
    fun aResultExpiredDuringTheLookupIsNeverPublished() =
        runTest {
            var calls = 0
            val controller =
                ProfileGroupLastMessageController(
                    find = { _, now ->
                        calls++
                        if (calls == 1) {
                            delay(1_500)
                            found("stale", "stale", expiresAtMillis = now + DEADLINE_MILLIS)
                        } else {
                            ProfileGroupLastMessageResult.Exhausted
                        }
                    },
                    canApply = { true },
                    nowMillis = { testScheduler.currentTime },
                )

            controller.start(backgroundScope, CONTEXT)
            runCurrent()
            advanceTimeBy(1_500)
            runCurrent()
            advanceTimeBy(1)
            runCurrent()

            assertEquals(ProfileGroupLastMessageUiState.Exhausted, controller.state)
            assertEquals(2, calls)
        }

    /** A shown message deleted or hidden while the sheet stays open is revoked and re-read at once. */
    @Test
    fun affectedShownMessageRefreshesToThePreviousEligibleOne() =
        runTest {
            var calls = 0
            val controller =
                controller { _, _ ->
                    calls++
                    if (calls == 1) found("m1", "newest") else found("m0", "previous")
                }

            controller.start(backgroundScope, CONTEXT)
            runCurrent()
            assertEquals(
                ProfileGroupLastMessageUiState.Found("m1", "newest", 1_700_000_000uL),
                controller.state,
            )

            // An unrelated change leaves the shown row alone.
            controller.refreshIfShownAffected(setOf("someone-elses-message"))
            runCurrent()
            assertEquals(1, calls)

            controller.refreshIfShownAffected(setOf("M1"))
            // Revoked synchronously, before the refresh answers.
            assertEquals(ProfileGroupLastMessageUiState.Loading, controller.state)
            runCurrent()
            assertEquals(
                ProfileGroupLastMessageUiState.Found("m0", "previous", 1_700_000_000uL),
                controller.state,
            )
            assertEquals(2, calls)
        }

    /** Refresh never disturbs a settled Exhausted or an Unavailable awaiting its explicit Retry. */
    @Test
    fun refreshOutsideFoundIsANoOp() =
        runTest {
            var calls = 0
            val exhausted =
                controller { _, _ ->
                    calls++
                    ProfileGroupLastMessageResult.Exhausted
                }
            exhausted.start(backgroundScope, CONTEXT)
            runCurrent()
            exhausted.refreshIfShownAffected(setOf("m1"))
            runCurrent()
            assertEquals(ProfileGroupLastMessageUiState.Exhausted, exhausted.state)
            assertEquals(1, calls)

            val unavailable =
                controller { _, _ ->
                    calls++
                    ProfileGroupLastMessageResult.Unavailable
                }
            unavailable.start(backgroundScope, CONTEXT)
            runCurrent()
            unavailable.refreshIfShownAffected(setOf("m1"))
            runCurrent()
            assertEquals(ProfileGroupLastMessageUiState.Unavailable, unavailable.state)
            assertEquals(2, calls)
        }

    /** Delivers invalidation while the initial answer is in flight and checks that it never becomes tappable. */
    @Test
    fun affectedReadResultIsNeverPublishedBeforeItIsRefreshed() =
        runTest {
            val finishFirst = CompletableDeferred<Unit>()
            val finishRefresh = CompletableDeferred<Unit>()
            var reads = 0
            val controller =
                controller { _, _ ->
                    if (++reads == 1) {
                        finishFirst.await()
                        found("shown", "eight")
                    } else {
                        finishRefresh.await()
                        found("shown", "nine")
                    }
                }
            controller.start(this, CONTEXT)
            runCurrent()
            controller.refreshIfShownAffected(setOf("SHOWN"))
            finishFirst.complete(Unit)
            runCurrent()
            assertEquals(2, reads)
            assertEquals(ProfileGroupLastMessageUiState.Loading, controller.state)
            finishRefresh.complete(Unit)
            runCurrent()
            assertEquals("nine", (controller.state as ProfileGroupLastMessageUiState.Found).preview)
        }

    /**
     * Delivers a change for another message while loading and checks that the current answer settles after one read.
     */
    @Test
    fun unrelatedChangesDuringReadDoNotStartAnotherLookup() =
        runTest {
            val finish = CompletableDeferred<Unit>()
            var reads = 0
            val controller =
                controller { _, _ ->
                    reads++
                    finish.await()
                    found("shown", "eight")
                }
            controller.start(this, CONTEXT)
            runCurrent()
            controller.refreshIfShownAffected(setOf("unrelated"))
            finish.complete(Unit)
            runCurrent()
            assertEquals(1, reads)
            assertEquals("shown", (controller.state as ProfileGroupLastMessageUiState.Found).messageIdHex)
        }

    /** The open chat's answer shows before the first read and stays until that read replaces it. */
    @Test
    fun aLoadedMessageShowsUntilTheReadConfirmsOrReplacesIt() =
        runTest {
            val finish = CompletableDeferred<Unit>()
            val controller =
                controller(loaded = found("loaded", "from the chat")) { _, _ ->
                    finish.await()
                    found("newer", "from storage")
                }
            assertEquals("loaded", controller.shownMessageId())
            controller.start(backgroundScope, CONTEXT)
            runCurrent()
            assertEquals("loaded", controller.shownMessageId())
            finish.complete(Unit)
            runCurrent()
            assertEquals("newer", controller.shownMessageId())
        }

    /** A loaded message that is deleted or hidden during the read leaves at once, and that read cannot return it. */
    @Test
    fun anAffectedLoadedMessageLeavesAtOnce() =
        runTest {
            val finishRefresh = CompletableDeferred<Unit>()
            var reads = 0
            val controller =
                controller(loaded = found("loaded", "from the chat")) { _, _ ->
                    if (++reads == 1) awaitCancellation() else finishRefresh.await()
                    found("older", "still there")
                }
            controller.start(backgroundScope, CONTEXT)
            runCurrent()
            controller.refreshIfShownAffected(setOf("LOADED"))
            assertEquals(ProfileGroupLastMessageUiState.Loading, controller.state)
            finishRefresh.complete(Unit)
            runCurrent()
            assertEquals("older", controller.shownMessageId())
            assertEquals(2, reads)
        }

    /** The confirming read may find a message that was removed meanwhile, so it is read again before it shows. */
    @Test
    fun aRemovedMessageFoundByTheConfirmingReadIsReadAgain() =
        runTest {
            val finish = CompletableDeferred<Unit>()
            var reads = 0
            val controller =
                controller(loaded = found("loaded", "from the chat")) { _, _ ->
                    if (++reads == 1) {
                        finish.await()
                        found("removed", "gone")
                    } else {
                        found("loaded", "from the chat")
                    }
                }
            controller.start(backgroundScope, CONTEXT)
            runCurrent()
            controller.refreshIfShownAffected(setOf("removed"))
            assertEquals("loaded", controller.shownMessageId())
            finish.complete(Unit)
            runCurrent()
            assertEquals("loaded", controller.shownMessageId())
            assertEquals(2, reads)
        }

    /** A disappearing loaded message leaves at its deadline even while the read is still running. */
    @Test
    fun aLoadedMessageLeavesAtItsDeadlineDuringTheRead() =
        runTest {
            val controller =
                ProfileGroupLastMessageController(
                    find = { _, _ -> awaitCancellation() },
                    canApply = { true },
                    nowMillis = { testScheduler.currentTime },
                    loaded = found("expiring", "soon gone", expiresAtMillis = DEADLINE_MILLIS),
                )
            backgroundScope.launch { controller.expireLoadedAnswer() }
            controller.start(backgroundScope, CONTEXT)
            runCurrent()
            assertEquals("expiring", controller.shownMessageId())
            advanceTimeBy(DEADLINE_MILLIS)
            runCurrent()
            assertEquals(ProfileGroupLastMessageUiState.Loading, controller.state)
        }

    /** Two live transcript arrivals do not restart a read that already includes the later one. */
    @Test
    fun theConfirmingReadCanIncludeTwoNewLoadedMessages() =
        runTest {
            val first = found("first", "First")
            val second = found("next", "Next")
            val latest = found("top", "Top")
            val pending = CompletableDeferred<ProfileGroupLastMessageResult>()
            var reads = 0
            val controller =
                controller(loaded = first) { _, _ ->
                    reads++
                    pending.await()
                }
            controller.start(backgroundScope, CONTEXT)
            runCurrent()
            controller.applyLoadedAnswer(second)
            assertEquals(second.messageIdHex, controller.shownMessageId())
            controller.applyLoadedAnswer(latest)
            runCurrent()
            assertEquals(1, reads)

            pending.complete(latest)
            runCurrent()
            assertEquals(1, reads)
            assertEquals(latest.messageIdHex, controller.shownMessageId())
        }

    /** The mount can change before the loaded observer sees it; read settlement still rejects the old preview. */
    @Test
    fun completionChecksTheLoadedAnswerBeforeItsObserverRuns() =
        runTest {
            val first = found("first", "First")
            val latest = found("latest", "Latest")
            var loaded = first
            val pending = CompletableDeferred<ProfileGroupLastMessageResult>()
            val replacement = CompletableDeferred<ProfileGroupLastMessageResult>()
            var reads = 0
            val controller =
                ProfileGroupLastMessageController(
                    loaded = first,
                    loadedNow = { loaded },
                    find = { _, _ -> if (++reads == 1) pending.await() else replacement.await() },
                    canApply = { true },
                )
            controller.start(backgroundScope, CONTEXT)
            runCurrent()
            loaded = latest

            pending.complete(first)
            runCurrent()
            assertEquals(2, reads)
            assertEquals(latest.messageIdHex, controller.shownMessageId())
            replacement.complete(latest)
            runCurrent()
            assertEquals(latest.messageIdHex, controller.shownMessageId())
        }

    /** The deadline follows a newer loaded answer while its confirmation is still pending. */
    @Test
    fun aReplacementLoadedAnswerExpiresWhileItsConfirmationIsHeld() =
        runTest {
            val first = found("first", "First")
            val replacement = found("latest", "Latest", expiresAtMillis = DEADLINE_MILLIS)
            val controller =
                ProfileGroupLastMessageController(
                    find = { _, _ -> awaitCancellation() },
                    canApply = { true },
                    nowMillis = { testScheduler.currentTime },
                    loaded = first,
                )
            backgroundScope.launch { controller.expireLoadedAnswer() }
            controller.start(backgroundScope, CONTEXT)
            runCurrent()
            val arrival = ProfileLastMessagePosition(replacement.timelineAt, replacement.messageIdHex)
            controller.refreshForNewMessage(arrival)
            assertEquals(first.messageIdHex, controller.shownMessageId())
            controller.applyLoadedAnswer(replacement)
            Snapshot.sendApplyNotifications()
            runCurrent()
            assertEquals(replacement.messageIdHex, controller.shownMessageId())

            advanceTimeBy(DEADLINE_MILLIS)
            runCurrent()
            assertEquals(ProfileGroupLastMessageUiState.Loading, controller.state)
        }

    /** A failed read says so instead of leaving an unconfirmed message on screen. */
    @Test
    fun aFailedReadReplacesTheLoadedMessage() =
        runTest {
            val controller =
                controller(loaded = found("loaded", "from the chat")) { _, _ ->
                    ProfileGroupLastMessageResult.Unavailable
                }
            controller.start(backgroundScope, CONTEXT)
            runCurrent()
            assertEquals(ProfileGroupLastMessageUiState.Unavailable, controller.state)
        }

    /** The message the row offers to open, or null when it offers none. */
    private fun ProfileGroupLastMessageController.shownMessageId(): String? {
        val found = state as? ProfileGroupLastMessageUiState.Found
        return found?.messageIdHex
    }

    /** Binds the controller to the test scheduler and a controllable presentation owner. */
    private fun controller(
        canApply: () -> Boolean = { true },
        loaded: ProfileGroupLastMessageResult.Found? = null,
        find: suspend (ProfileGroupContext, Long) -> ProfileGroupLastMessageResult,
    ) = ProfileGroupLastMessageController(find = find, canApply = canApply, loaded = loaded)

    /** Builds a lookup answer with a known posting time and an optional disappearing deadline. */
    private fun found(
        id: String,
        preview: String,
        expiresAtMillis: Long? = null,
    ) = ProfileGroupLastMessageResult.Found(
        messageIdHex = id,
        timelineAt = 1_700_000_000uL,
        preview = preview,
        expiresAtMillis = expiresAtMillis,
    )

    private companion object {
        val CONTEXT = ProfileGroupContext("account", "aa".repeat(32), "bb".repeat(32))
        const val DEADLINE_MILLIS = 1_000L
    }
}
