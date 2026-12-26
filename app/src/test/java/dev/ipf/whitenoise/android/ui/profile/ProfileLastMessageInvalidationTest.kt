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
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.record
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
            val controller =
                ProfileGroupLastMessageController(
                    find = { _, _ ->
                        if (++reads == 1) {
                            ProfileGroupLastMessageResult.Found(SHOWN_ID, 10uL, "First", null)
                        } else {
                            ProfileGroupLastMessageResult.Found("new", 20uL, "Second", null)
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

            controller.onProjectionEvent(projectionEvent(listOf(upsert(newMessage))), context)
            runCurrent()
            assertEquals(2, reads)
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
