package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import org.junit.Assert.assertEquals
import org.junit.Test

/** Which Settings → Chat folders counts are lower bounds for folders that only filter held rows (#6387). */
class ChatFolderPartialCountTest {
    private val people = ChatFolderRule(includeMemberPubkeys = setOf("b".repeat(64)))
    private val title = ChatFolderRule(keyword = "needle")
    private val rules = mapOf("people" to people, "title" to title)

    /** While the held rows may be missing chats, every loaded-row folder counts a lower bound. */
    @Test
    fun everyLoadedRowFolderIsPartialWhileHeldRowsStopShort() {
        val held = listOf(item("g1", resolved = true))
        assertEquals(setOf("people", "title"), partial(heldRowsPartial = true, held))
    }

    /** With every chat held, a people folder stays a lower bound until each held chat's members have loaded. */
    @Test
    fun peopleFolderIsPartialUntilEveryHeldRosterLoads() {
        assertEquals(setOf("people"), partial(heldRowsPartial = false, listOf(item("g1", resolved = false))))
        assertEquals(emptySet<String>(), partial(heldRowsPartial = false, listOf(item("g1", resolved = true))))
    }

    /** The lower-bound folders for [held] rows. */
    private fun partial(
        heldRowsPartial: Boolean,
        held: List<ChatListItem>,
    ): Set<String> = partialCountFolderIds(rules.keys, heldRowsPartial, rules::get, held, emptyList())

    /** A held group chat whose members have loaded when [resolved]. */
    private fun item(
        groupIdHex: String,
        resolved: Boolean,
    ): ChatListItem =
        ChatListItem(
            group = UiOtherFixtures.groupRecord(groupIdHex, "nostr-$groupIdHex"),
            latest = null,
            otherMemberAccount = null,
            memberCount = 2,
            memberSnapshot = GroupMemberSnapshot(listOf(StateRecords.groupMember("c".repeat(64)))).takeIf { resolved },
            projection = UiOtherFixtures.chatListRow(groupIdHex, "Group $groupIdHex"),
        )
}
