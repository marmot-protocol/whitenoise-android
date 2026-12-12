package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Test

/** Table-driven coverage of the unified message deletion-capability matrix. */
class MessageDeleteAuthorizationTest {
    private data class Row(
        val name: String,
        val direct: Boolean,
        val mine: Boolean,
        val admin: Boolean,
        val forMe: Boolean,
        val forAll: Boolean,
        val localSupported: Boolean = true,
        val remoteSupported: Boolean = true,
        val alreadyDeleted: Boolean = false,
    )

    private val matrix =
        listOf(
            Row("direct + own message", direct = true, mine = true, admin = false, forMe = true, forAll = true),
            Row("direct + another participant's message", true, false, false, forMe = true, forAll = false),
            Row(
                "direct + another participant's message + admin flag",
                direct = true,
                mine = false,
                admin = true,
                forMe = true,
                forAll = false,
            ),
            Row("group + own message", direct = false, mine = true, admin = false, forMe = true, forAll = true),
            Row("group + another member's message as admin/owner", false, false, true, forMe = true, forAll = true),
            Row(
                "group + another member's message as regular member",
                direct = false,
                mine = false,
                admin = false,
                forMe = true,
                forAll = false,
            ),
            Row(
                "already deleted message offers local cleanup only",
                direct = false,
                mine = true,
                admin = true,
                forMe = true,
                forAll = false,
                alreadyDeleted = true,
            ),
            Row(
                "no usable message id supports no deletion",
                direct = false,
                mine = true,
                admin = true,
                forMe = false,
                forAll = false,
                localSupported = false,
                remoteSupported = false,
            ),
            Row(
                "group admin without a publish path deletes locally only",
                direct = false,
                mine = false,
                admin = true,
                forMe = true,
                forAll = false,
                remoteSupported = false,
            ),
            Row(
                "own message without a publish path deletes locally only",
                direct = true,
                mine = true,
                admin = false,
                forMe = true,
                forAll = false,
                remoteSupported = false,
            ),
        )

    @Test
    fun capabilityMatrix() {
        matrix.forEach { row ->
            val capability =
                messageDeleteCapability(
                    isDirectConversation = row.direct,
                    mine = row.mine,
                    selfIsAdmin = row.admin,
                    localDeleteSupported = row.localSupported,
                    remoteDeleteSupported = row.remoteSupported,
                    alreadyDeleted = row.alreadyDeleted,
                    moderationDeleteSupported = true,
                )
            assertEquals("${row.name}: canDeleteForMe", row.forMe, capability.canDeleteForMe)
            assertEquals("${row.name}: canDeleteForEveryone", row.forAll, capability.canDeleteForEveryone)
        }
    }

    @Test
    fun canDeleteAtAllIsTheUnionOfBothScopes() {
        assertEquals(false, MessageDeleteCapability(false, canDeleteForEveryone = false).canDeleteAtAll)
        assertEquals(true, MessageDeleteCapability(true, canDeleteForEveryone = false).canDeleteAtAll)
        assertEquals(true, MessageDeleteCapability(false, canDeleteForEveryone = true).canDeleteAtAll)
    }

    @Test
    fun moderationShipsOnAndOffersDeleteForEveryoneToGroupAdmins() {
        assertEquals(true, GROUP_MODERATION_DELETE_SUPPORTED)
        val capability =
            messageDeleteCapability(
                isDirectConversation = false,
                mine = false,
                selfIsAdmin = true,
                localDeleteSupported = true,
                remoteDeleteSupported = true,
                alreadyDeleted = false,
            )
        assertEquals(true, capability.canDeleteForMe)
        assertEquals(true, capability.canDeleteForEveryone)
    }
}
