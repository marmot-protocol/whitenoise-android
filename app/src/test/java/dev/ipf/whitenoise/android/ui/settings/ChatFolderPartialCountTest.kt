package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.core.SmartFolderAccountFacts
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.FolderMode
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.SmartFolderCodec
import dev.ipf.whitenoise.android.state.SmartFolderFilter
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.heldRowCountIsLowerBound
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a Settings → Chat folders count over held rows is only a lower bound (#6387). */
class ChatFolderPartialCountTest {
    private val self = "c".repeat(64)
    private val agent = "a".repeat(64)
    private val other = "b".repeat(64)
    private val people = ChatFolderRule(includeMemberPubkeys = setOf(other))
    private val title = ChatFolderRule(keyword = "needle")
    private val facts = SmartFolderAccountFacts.UNKNOWN
    private val withoutAgent =
        SmartFolderFilter
            .Condition(FolderField.PARTICIPANTS, FolderMode.EXCLUDES, setOf(agent))
            .let { SmartFolderFilter.Group(children = listOf(it)) }
            .let { ChatFolderRule(smartFilter = SmartFolderCodec.encode(it)) }

    /** While the held rows may be missing chats, every held-row count is a lower bound, and exact once they are not. */
    @Test
    fun everyHeldRowCountIsALowerBoundWhileHeldRowsMayMissChats() {
        val held = listOf(group("g1", resolved = true))
        assertTrue(lowerBound(rowsMayMissChats = true, title, held))
        assertTrue(lowerBound(rowsMayMissChats = true, people, held))
        assertFalse(lowerBound(rowsMayMissChats = false, title, held))
    }

    /** With every chat held, a people count stays a lower bound until each held chat's members have loaded. */
    @Test
    fun peopleCountIsALowerBoundUntilEveryHeldRosterLoads() {
        assertTrue(lowerBound(rowsMayMissChats = false, people, listOf(group("g1", resolved = false))))
        assertFalse(lowerBound(rowsMayMissChats = false, people, listOf(group("g1", resolved = true))))
    }

    /** A participants rule cannot judge a direct chat whose roster lists only self until its counterpart resolves. */
    @Test
    fun participantCountIsALowerBoundWhileADirectCounterpartIsUnresolved() {
        assertTrue(lowerBound(rowsMayMissChats = false, withoutAgent, listOf(direct("dm", counterpart = null))))
        assertFalse(lowerBound(rowsMayMissChats = false, withoutAgent, listOf(direct("dm", counterpart = other))))
    }

    /** A chat placed in or out of the folder by hand keeps its place, so an undecided one leaves the count exact. */
    @Test
    fun handPlacedChatsNeverKeepACountALowerBound() {
        val placed = setOf("dm", "g1")
        val unresolved = listOf(direct("dm", counterpart = null))
        assertTrue(lowerBound(rowsMayMissChats = false, withoutAgent, unresolved))
        assertFalse(lowerBound(rowsMayMissChats = false, withoutAgent, unresolved, placed))
        assertFalse(lowerBound(rowsMayMissChats = false, people, listOf(group("g1", resolved = false)), placed))
    }

    /** Whether [rule]'s count over [held] is a lower bound, with the [placed] chats put in or out by hand. */
    private fun lowerBound(
        rowsMayMissChats: Boolean,
        rule: ChatFolderRule,
        held: List<ChatListItem>,
        placed: Set<String> = emptySet(),
    ): Boolean = held.heldRowCountIsLowerBound(rowsMayMissChats, rule, placed, facts) { "Group" }

    /** A held group chat with [other] in it, whose members have loaded when [resolved]. */
    private fun group(
        groupIdHex: String,
        resolved: Boolean,
    ): ChatListItem =
        ChatListItem(
            group = UiOtherFixtures.groupRecord(groupIdHex, "nostr-$groupIdHex"),
            latest = null,
            otherMemberAccount = null,
            memberCount = 2,
            memberSnapshot = roster(self, other).takeIf { resolved },
            projection = UiOtherFixtures.chatListRow(groupIdHex, "Group $groupIdHex"),
        )

    /** A held direct chat whose roster lists only self, with [counterpart] resolved or not. */
    private fun direct(
        groupIdHex: String,
        counterpart: String?,
    ): ChatListItem =
        ChatListItem(
            group = UiOtherFixtures.groupRecord(groupIdHex, "nostr-$groupIdHex"),
            latest = null,
            otherMemberAccount = counterpart,
            memberCount = 2,
            memberSnapshot = roster(self),
            projection =
                UiOtherFixtures
                    .chatListRow(groupIdHex, "Chat $groupIdHex")
                    .copy(conversationKind = ChatConversationKindFfi.DIRECT),
        )

    /** A loaded roster of [members]. */
    private fun roster(vararg members: String) = GroupMemberSnapshot(members.map { StateRecords.groupMember(it) })
}
