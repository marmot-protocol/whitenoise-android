package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemBodyParser
import dev.ipf.whitenoise.android.core.agent.AgentRightHolders
import dev.ipf.whitenoise.android.core.agent.AgentSessionRights
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Display-only rights notes: whom an approval or a prompt is limited to, and the owner's session label. */
class AgentRightsNotesTest {
    private val viewer = "11".repeat(32)
    private val alice = "22".repeat(32)
    private val bob = "33".repeat(32)

    @Test
    fun keepsTheMembersWhenTheViewerIsNotListed() {
        val holders = AgentRightHolders.Members(listOf(alice, bob, alice.uppercase()))
        assertEquals(listOf(alice, bob), holders.limitedExcluding(viewer))
    }

    @Test
    fun anEmptyListLimitsToNobody() {
        assertEquals(emptyList<String>(), AgentRightHolders.Members(emptyList()).limitedExcluding(viewer))
    }

    @Test
    fun staysQuietWhenTheViewerIsListedOrEveryoneMayAct() {
        assertNull(AgentRightHolders.Members(listOf(alice, viewer.uppercase())).limitedExcluding(viewer))
        assertNull(AgentRightHolders.Everyone.limitedExcluding(viewer))
        assertNull(AgentRightHolders.Members(listOf(alice)).limitedExcluding(null))
        assertNull(null.limitedExcluding(viewer))
    }

    @Test
    fun approvalHoldersFollowTheApproveRightOnly() {
        val rights = AgentSessionRights(AgentRightHolders.Everyone, AgentRightHolders.Members(listOf(alice)))
        assertEquals(listOf(alice), approvalHolderKeys(rights, viewer))
        val promptOnly = AgentSessionRights(AgentRightHolders.Members(listOf(alice)), AgentRightHolders.Everyone)
        assertNull(approvalHolderKeys(promptOnly, viewer))
        assertNull(approvalHolderKeys(null, viewer))
    }

    @Test
    fun parserReadsTheOwnerLabel() {
        fun session(extra: String) =
            AgentItemBodyParser.parse(
                JSONObject("""{"type":"session","body":{"settings":[]$extra}}"""),
            ) as AgentItemBody.Session

        assertEquals("laptop", session(""","label":"laptop"""").label)
        assertNull(session("").label)
        assertNull(session(""","label":""""").label)
    }
}
