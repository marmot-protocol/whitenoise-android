package dev.ipf.whitenoise.android.ui.profile

import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.RuntimeProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi.Remove
import dev.ipf.marmotkit.TimelineMessageChangeFfi.Upsert
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.state.ProfileGroupContext
import dev.ipf.whitenoise.android.state.ProfileGroupLastMessageResult
import dev.ipf.whitenoise.android.state.RuntimeEventStream
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.record
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The profile tracks removals, edits and ineligible rows in its own account and group (#4892). */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileLastMessageInvalidationTest {
    /** Replays one removal against the active group and two unrelated contexts. */
    @Test fun removalMatchesOnlyTheCurrentAccountAndGroup() {
        val event = projectionEvent(listOf(Remove(SHOWN_ID, TimelineRemoveReasonFfi.INVALIDATED)))
        assertEquals(listOf(SHOWN_ID), profileLastMessageAffectedIds(event, ACCOUNT, GROUP))
        assertEquals(emptyList<String>(), profileLastMessageAffectedIds(event, OTHER_ACCOUNT, GROUP))
        assertEquals(emptyList<String>(), profileLastMessageAffectedIds(event, ACCOUNT, OTHER_GROUP))
    }

    /** Distinguishes edit, import and eligibility changes from incoming messages and reactions. */
    @Test fun editsAndIneligibleMessagesAreTrackedButOrdinaryUpsertsAreSkipped() {
        val live = record(GROUP, SHOWN_ID, at = 10uL)
        val event =
            projectionEvent(
                listOf(
                    upsert(live.copy(messageIdHex = "new")),
                    upsert(live.copy(messageIdHex = "reacted"), TimelineUpdateTriggerFfi.REACTION_ADDED),
                    upsert(live, TimelineUpdateTriggerFfi.MESSAGE_EDITED_OR_REPROJECTED),
                    upsert(live.copy(messageIdHex = "imported-edit"), TimelineUpdateTriggerFfi.SNAPSHOT_REFRESH),
                    upsert(live.copy(messageIdHex = "deleted", deleted = true)),
                    upsert(live.copy(messageIdHex = "invalidated", invalidationStatus = "LosingBranch")),
                ),
            )
        assertEquals(
            listOf(SHOWN_ID, "imported-edit", "deleted", "invalidated"),
            profileLastMessageAffectedIds(event, ACCOUNT, GROUP),
        )
    }

    /** An eligible arrival replaces a fully confirmed preview, even though its old source did not change. */
    @Test fun anEligibleNewMessageReplacesAConfirmedPreview() =
        runTest {
            var reads = 0
            val member = "ab".repeat(32)
            val context = ProfileGroupContext(ACCOUNT, GROUP, member)
            val newerRead = CompletableDeferred<ProfileGroupLastMessageResult>()
            val controller =
                ProfileGroupLastMessageController(
                    find = { _, _ ->
                        if (++reads == 1) {
                            ProfileGroupLastMessageResult.Found(SHOWN_ID, 10uL, "First", null)
                        } else {
                            newerRead.await()
                        }
                    },
                    canApply = { true },
                )
            controller.start(this, context)
            runCurrent()
            assertEquals(SHOWN_ID, (controller.state as ProfileGroupLastMessageUiState.Found).messageIdHex)

            val newMessage = record(GROUP, "new", at = 20uL, sender = member)
            val otherSenderMessage = newMessage.copy(sender = "cd".repeat(32))
            controller.onProjectionEvent(projectionEvent(listOf(upsert(otherSenderMessage))), context)
            controller.onProjectionEvent(projectionEvent(listOf(upsert(newMessage.copy(kind = 7uL)))), context)
            runCurrent()
            assertEquals(1, reads)

            val olderArrival = newMessage.copy(messageIdHex = "older", timelineAt = 9uL)
            controller.onProjectionEvent(projectionEvent(listOf(upsert(olderArrival))), context)
            runCurrent()
            assertEquals(1, reads)
            assertEquals(SHOWN_ID, (controller.state as ProfileGroupLastMessageUiState.Found).messageIdHex)

            controller.onProjectionEvent(projectionEvent(listOf(upsert(newMessage))), context)
            runCurrent()
            assertEquals(2, reads)
            assertEquals(SHOWN_ID, (controller.state as ProfileGroupLastMessageUiState.Found).messageIdHex)
            newerRead.complete(ProfileGroupLastMessageResult.Found("new", 20uL, "Second", null))
            runCurrent()
            assertEquals("new", (controller.state as ProfileGroupLastMessageUiState.Found).messageIdHex)
        }

    /** A search already in flight cannot publish an older result after a matching arrival. */
    @Test fun aNewMessageDuringConfirmationRereadsBeforePublishing() =
        runTest {
            val first = CompletableDeferred<ProfileGroupLastMessageResult>()
            var reads = 0
            val member = "ab".repeat(32)
            val context = ProfileGroupContext(ACCOUNT, GROUP, member)
            val newMessage = ProfileGroupLastMessageResult.Found("new", 20uL, "Second", null)
            val controller =
                ProfileGroupLastMessageController(
                    find = { _, _ -> if (++reads == 1) first.await() else newMessage },
                    canApply = { true },
                )
            controller.start(this, context)
            runCurrent()
            val event = projectionEvent(listOf(upsert(record(GROUP, "new", at = 20uL, sender = member))))
            controller.onProjectionEvent(event, context)
            runCurrent()
            assertEquals(1, reads)
            first.complete(ProfileGroupLastMessageResult.Found(SHOWN_ID, 10uL, "First", null))
            runCurrent()
            assertEquals(2, reads)
            assertEquals("new", (controller.state as ProfileGroupLastMessageUiState.Found).messageIdHex)
        }

    /** A read that already includes the newest arrival settles even when arrivals continue. */
    @Test fun eachReadCanSettleWithTheMessageThatArrivedDuringIt() =
        runTest {
            var pending = CompletableDeferred<ProfileGroupLastMessageResult>()
            var reads = 0
            val member = "ab".repeat(32)
            val context = ProfileGroupContext(ACCOUNT, GROUP, member)
            val controller =
                ProfileGroupLastMessageController(
                    find = { _, _ ->
                        reads++
                        pending.await()
                    },
                    canApply = { true },
                )
            controller.start(this, context)
            runCurrent()
            for (index in 1..3) {
                val timestamp = index.toULong() * 10uL
                val id = "newest-$index"
                val arrived = record(GROUP, id, at = timestamp, sender = member)
                controller.onProjectionEvent(projectionEvent(listOf(upsert(arrived))), context)
                val olderTie = arrived.copy(messageIdHex = "less-recent-$index")
                controller.onProjectionEvent(projectionEvent(listOf(upsert(olderTie))), context)
                pending.complete(ProfileGroupLastMessageResult.Found(id, timestamp, "Message $index", null))
                runCurrent()
                assertEquals(index, reads)
                assertEquals(id, (controller.state as ProfileGroupLastMessageUiState.Found).messageIdHex)

                if (index < 3) {
                    pending = CompletableDeferred()
                    val next = record(GROUP, "first-arrival", at = timestamp + 1uL, sender = member)
                    controller.onProjectionEvent(projectionEvent(listOf(upsert(next))), context)
                    runCurrent()
                }
            }
        }

    /** Reopening a closed stream covers the missed arrival and continues receiving later events. */
    @Test
    fun aClosedProjectionWithdrawsThePreviewAcrossFailedReopenAndKeepsWatching() =
        runTest {
            var stored: ProfileGroupLastMessageResult =
                ProfileGroupLastMessageResult.Found(SHOWN_ID, 10uL, "First", null)
            val projection = ReopeningProjection(failedOpens = setOf(2, 3))
            var reads = 0
            val member = "ab".repeat(32)
            val context = ProfileGroupContext(ACCOUNT, GROUP, member)
            val controller =
                ProfileGroupLastMessageController(
                    find = { _, _ ->
                        reads++
                        stored
                    },
                    canApply = { true },
                )
            val observer = watchProjection(projection, controller, context)
            runCurrent()
            assertEquals(1, reads)
            assertEquals(SHOWN_ID, (controller.state as ProfileGroupLastMessageUiState.Found).messageIdHex)
            projection.first.close()
            runCurrent()
            assertEquals(1, projection.disposals)
            assertEquals(ProfileGroupLastMessageUiState.Unavailable, controller.state)
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(2, projection.opens)

            // The chat's deletion commits to local history while the profile stream cannot reopen.
            stored = ProfileGroupLastMessageResult.Exhausted
            assertEquals(ProfileGroupLastMessageUiState.Unavailable, controller.state)
            assertEquals(1, reads)
            controller.retry()
            runCurrent()
            assertEquals(3, projection.opens)
            assertEquals(ProfileGroupLastMessageUiState.Unavailable, controller.state)
            assertEquals(1, reads)
            controller.retry()
            runCurrent()
            assertEquals(4, projection.opens)
            assertEquals(2, reads)
            assertEquals(ProfileGroupLastMessageUiState.Exhausted, controller.state)

            stored = ProfileGroupLastMessageResult.Found("live", 30uL, "Live", null)
            val event = projectionEvent(listOf(upsert(record(GROUP, "live", at = 30uL, sender = member))))
            assertTrue(projection.resumed.trySend(event).isSuccess)
            runCurrent()
            assertEquals(3, reads)
            assertEquals("live", (controller.state as ProfileGroupLastMessageUiState.Found).messageIdHex)
            observer.cancel()
            runCurrent()
            assertEquals(2, projection.disposals)
        }

    /** The first open can fail too. Retry starts the read after a new subscription exists. */
    @Test
    fun firstProjectionFailureOffersRetryWithoutReadingUnobservedHistory() =
        runTest {
            val projection = ReopeningProjection(failedOpens = setOf(1))
            var reads = 0
            val context = ProfileGroupContext(ACCOUNT, GROUP, "ab".repeat(32))
            val controller =
                ProfileGroupLastMessageController(
                    find = { _, _ ->
                        reads++
                        ProfileGroupLastMessageResult.Found(SHOWN_ID, 10uL, "First", null)
                    },
                    canApply = { true },
                )
            watchProjection(projection, controller, context)
            runCurrent()
            assertEquals(ProfileGroupLastMessageUiState.Unavailable, controller.state)
            assertEquals(0, reads)

            controller.retry()
            runCurrent()
            assertEquals(2, projection.opens)
            assertEquals(1, reads)
            assertEquals(SHOWN_ID, (controller.state as ProfileGroupLastMessageUiState.Found).messageIdHex)
        }

    private fun TestScope.watchProjection(
        projection: ReopeningProjection,
        controller: ProfileGroupLastMessageController,
        context: ProfileGroupContext,
    ) = backgroundScope.launch {
        observeProfileProjection(
            open = projection::open,
            hasRuntime = { true },
            start = { controller.start(backgroundScope, context) },
            lose = controller::loseProjection,
            recover = controller::restoreProjection,
            awaitRetry = controller::awaitProjectionRetry,
            onEvent = { controller.onProjectionEvent(it, context) },
            io = StandardTestDispatcher(testScheduler),
        )
    }

    private class ReopeningProjection(
        private val failedOpens: Set<Int>,
    ) {
        val first = Channel<MarmotEventFfi>()
        val resumed = Channel<MarmotEventFfi>()
        var opens = 0
            private set
        var disposals = 0
            private set

        fun open(): RuntimeEventStream {
            opens++
            check(opens !in failedOpens) { "projection subscription could not open" }
            val events = if (opens == 1) first else resumed
            return object : RuntimeEventStream {
                override suspend fun next() = events.receiveCatching().getOrNull()

                override fun destroy() {
                    disposals++
                }
            }
        }
    }

    private fun upsert(
        message: TimelineMessageRecordFfi,
        trigger: TimelineUpdateTriggerFfi = TimelineUpdateTriggerFfi.NEW_MESSAGE,
    ) = Upsert(trigger, message)

    /** Wraps timeline changes in the account-scoped event the profile actually consumes. */
    private fun projectionEvent(changes: List<TimelineMessageChangeFfi>) =
        MarmotEventFfi.ProjectionUpdated(
            RuntimeProjectionUpdateFfi(
                "id",
                ACCOUNT,
                TimelineProjectionUpdateFfi(
                    GROUP,
                    emptyList(),
                    changes,
                    null,
                    ChatListUpdateTriggerFfi.NEW_GROUP,
                ),
            ),
        )

    private companion object {
        const val ACCOUNT = "account-a"
        const val OTHER_ACCOUNT = "account-b"
        const val GROUP = "group-a"
        const val OTHER_GROUP = "group-b"
        const val SHOWN_ID = "shown-message"
    }
}
