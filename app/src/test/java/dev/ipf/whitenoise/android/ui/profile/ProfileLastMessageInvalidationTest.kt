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
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.record
import org.junit.Assert.assertEquals
import org.junit.Test

/** The profile tracks removals, edits and ineligible rows in its own account and group (#4892). */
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
