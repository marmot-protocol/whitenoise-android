package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.GroupLifecycleStateFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A chat can be read-only even when the account is still on the roster. */
class ReinitLifecycleTest {
    /** The first painted frame must already refuse sends before a full group record arrives. */
    @Test fun reinitializedRowSeedsReadOnlyHistory() {
        val row = StateRecords.chatListRow("ab", lifecycleState = GroupLifecycleStateFfi.REINITIALIZED)
        val group = emptyGroupRecord(row)

        assertTrue(group.reinitialized)
        assertFalse(group.disbanded)
        assertTrue(group.isRetired)
        assertFalse(group.isJoinedAfterLeave())
        assertFalse(group.offersLocalAbandonment())
        assertFalse(row.belongsInActiveChats())
        assertTrue(group.endsVoiceTranscription())
        assertTrue(row.endsVoiceTranscription())
    }

    /** A transient or recoverable state must never silently become a permanent retirement. */
    @Test fun onlyDisbandedAndReinitializedGroupsAreRetired() {
        val retired = setOf(GroupLifecycleStateFfi.DISBANDED, GroupLifecycleStateFfi.REINITIALIZED)
        GroupLifecycleStateFfi.entries.forEach { state ->
            val row = StateRecords.chatListRow("ab", lifecycleState = state)
            assertEquals(state in retired, state.isRetired)
            assertEquals(state.isRetired, emptyGroupRecord(row).isRetired)
        }
    }
}
