package dev.ipf.whitenoise.android.ui.profile

import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.RuntimeProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi.Upsert
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.record
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Only the shown message's removal, deletion or invalidation refreshes the profile row (#4892). */
class ProfileLastMessageInvalidationTest {
    @Test fun removalOfTheShownMessageInvalidates() {
        val event =
            projectionEvent(
                listOf(TimelineMessageChangeFfi.Remove(SHOWN_ID, TimelineRemoveReasonFfi.INVALIDATED)),
            )
        assertTrue(profileLastMessageInvalidated(event, ACCOUNT, GROUP, SHOWN_ID))
        assertFalse(profileLastMessageInvalidated(event, OTHER_ACCOUNT, GROUP, SHOWN_ID))
        assertFalse(profileLastMessageInvalidated(event, ACCOUNT, OTHER_GROUP, SHOWN_ID))
        assertFalse(profileLastMessageInvalidated(event, ACCOUNT, GROUP, OTHER_ID))
    }

    @Test fun deletedOrInvalidatedUpsertsInvalidateButLiveOnesDoNot() {
        val live = record(GROUP, SHOWN_ID, at = 10uL)
        assertFalse(
            profileLastMessageInvalidated(
                projectionEvent(listOf(upsert(live))),
                ACCOUNT,
                GROUP,
                SHOWN_ID,
            ),
        )
        assertTrue(
            profileLastMessageInvalidated(
                projectionEvent(listOf(upsert(live.copy(deleted = true)))),
                ACCOUNT,
                GROUP,
                SHOWN_ID,
            ),
        )
        assertTrue(
            profileLastMessageInvalidated(
                projectionEvent(
                    listOf(upsert(live.copy(invalidationStatus = "LosingBranch"))),
                ),
                ACCOUNT,
                GROUP,
                SHOWN_ID,
            ),
        )
        assertFalse(
            profileLastMessageInvalidated(
                projectionEvent(
                    listOf(
                        upsert(record(GROUP, OTHER_ID, at = 10uL).copy(deleted = true)),
                    ),
                ),
                ACCOUNT,
                GROUP,
                SHOWN_ID,
            ),
        )
    }

    private fun upsert(message: TimelineMessageRecordFfi) = Upsert(TimelineUpdateTriggerFfi.NEW_MESSAGE, message)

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
        const val OTHER_ID = "other-message"
    }
}
