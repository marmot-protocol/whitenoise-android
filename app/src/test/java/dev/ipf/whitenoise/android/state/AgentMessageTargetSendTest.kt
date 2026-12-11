package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentMessageTargetSendTest {
    @Test
    fun directChatsNeverApplyPersistedAgentTarget() {
        assertFalse(
            isGroupMemberTarget(
                targetHex = AGENT_A,
                isDirect = true,
                membersLoaded = true,
                members = listOf(member(AGENT_A)),
            ),
        )
    }

    @Test
    fun unloadedOrEmptyRosterPreservesTargetUntilCommittedRosterArrives() {
        assertTrue(
            isGroupMemberTarget(
                targetHex = AGENT_A,
                isDirect = false,
                membersLoaded = false,
                members = listOf(member(AGENT_B)),
            ),
        )
        assertTrue(isGroupMemberTarget(AGENT_A, isDirect = false, membersLoaded = true, members = emptyList()))
    }

    @Test
    fun loadedRosterRequiresTargetToStillBeGroupMember() {
        assertTrue(
            isGroupMemberTarget(
                targetHex = AGENT_A,
                isDirect = false,
                membersLoaded = true,
                members = listOf(member(AGENT_A.uppercase()), member(AGENT_B)),
            ),
        )
        assertFalse(
            isGroupMemberTarget(
                targetHex = AGENT_A,
                isDirect = false,
                membersLoaded = true,
                members = listOf(member(AGENT_B)),
            ),
        )
    }

    @Test
    fun detachedDictationFailsClosedOnMissingRowOrEmptyRoster() {
        assertFalse(
            isDetachedGroupMemberTarget(
                targetHex = AGENT_A,
                rowPresent = false,
                isDirect = false,
                members = listOf(member(AGENT_A)),
            ),
        )
        assertFalse(
            isDetachedGroupMemberTarget(
                targetHex = AGENT_A,
                rowPresent = true,
                isDirect = false,
                members = emptyList(),
            ),
        )
        assertTrue(
            isDetachedGroupMemberTarget(
                targetHex = AGENT_A,
                rowPresent = true,
                isDirect = false,
                members = listOf(member(AGENT_A), member(AGENT_B)),
            ),
        )
    }

    private fun member(hex: String) = AppGroupMemberRecordFfi(hex, null, false)

    private companion object {
        val AGENT_A = "aa".repeat(32)
        val AGENT_B = "bb".repeat(32)
    }
}
