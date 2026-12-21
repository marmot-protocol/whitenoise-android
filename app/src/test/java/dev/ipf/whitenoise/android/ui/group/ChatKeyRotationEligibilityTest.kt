package dev.ipf.whitenoise.android.ui.group

import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.keyRotationEligible
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Key rotation is available only to verified members of an active chat. */
class ChatKeyRotationEligibilityTest {
    /** Both named groups and direct-chat shapes permit a member's self-update. */
    @Test
    fun activeGroupsAndDirectChatsAreEligible() {
        val group = conversationTimelineTestGroup()
        assertTrue(keyRotationEligible(group, true, true, false))
        assertTrue(keyRotationEligible(group.copy(profilePresent = false, name = ""), true, true, false))
    }

    /** Each membership and lifecycle gate independently hides the action. */
    @Test
    fun everyInactiveOrUnverifiedStateIsIneligible() {
        val group = conversationTimelineTestGroup()
        assertFalse("not a member", keyRotationEligible(group, false, true, false))
        assertFalse("unverified roster", keyRotationEligible(group, true, false, false))
        assertFalse("blocked leave", keyRotationEligible(group, true, true, true))
        val excluded =
            mapOf(
                "pending invite" to group.copy(pendingConfirmation = true),
                "leaving" to group.copy(leaveRequestPending = true),
                "disbanding" to group.copy(disbanding = true),
                "disbanded" to group.copy(disbanded = true),
                "reinitialized" to group.copy(reinitialized = true),
                "unrecoverable" to group.copy(unrecoverable = true),
            )
        excluded.forEach { (reason, record) ->
            assertFalse(reason, keyRotationEligible(record, true, true, false))
        }
    }
}
