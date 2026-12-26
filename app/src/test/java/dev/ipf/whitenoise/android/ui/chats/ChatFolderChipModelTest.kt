package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.whitenoise.android.core.chatFolderChatIds
import dev.ipf.whitenoise.android.state.ChatFolder
import dev.ipf.whitenoise.android.state.ChatFolderPreferences
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.SystemFolderKind
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatFolderChipModelTest {
    @Test fun optedInEmptyFoldersKeepTheirOrderAndZeroUnreadCount() {
        val hidden = ChatFolder("hidden", "Hidden", "", 0, null)
        val visible = ChatFolder("visible", "Visible", "", 1, null, showWhenEmpty = true)
        val chips = chips(folders = listOf(visible, hidden))
        assertEquals(listOf("visible"), chips.map { it.folderId })
        assertEquals(0, chips.single().trailingCount)
        assertTrue(chips(folders = listOf(visible.copy(showWhenEmpty = false))).isEmpty())
    }

    @Test fun defaultChipsHideWhenEmptyAndCountTheirUnread() {
        val chips =
            chips(
                folders = ChatFolderPreferences.systemFolders(),
                activeItems = listOf(item("g1", unread = true, members = 3), item("g2", unread = false, members = 2)),
            )
        // Archived hides (empty); Unread carries its count; Groups shows for
        // the 3-member chat — all purely from the seeded rules.
        assertEquals(
            listOf(SystemFolderKind.CHATS, SystemFolderKind.UNREAD, SystemFolderKind.GROUPS),
            chips.map { it.systemKind },
        )
        assertEquals(1, chips.first { it.systemKind == SystemFolderKind.UNREAD }.trailingCount)
        assertEquals(1, chips.first { it.systemKind == SystemFolderKind.GROUPS }.trailingCount)
    }

    @Test fun customFoldersShowOnlyWithMatchingChatsInConfiguredOrder() {
        val custom = ChatFolder("f1", "Work", "", order = 0, systemKind = null)
        val emptyCustom = ChatFolder("f2", "Empty", "", order = 1, systemKind = null)
        val chips =
            chips(
                folders = listOf(emptyCustom.copy(order = 1), custom.copy(order = 0)),
                activeItems = listOf(item("g1", unread = false, members = 2)),
                manual = mapOf("f1" to setOf("g1")),
            )
        assertEquals(listOf("f1"), chips.map { it.folderId })
        assertEquals("Work", chips.single().customLabel)
    }

    @Test fun selectedEmptyFolderRemainsVisible() {
        val selected = ChatFolder("f1", "Work", "", order = 0, systemKind = null)
        val chips = chips(folders = listOf(selected), selectedFolderId = selected.id)
        assertEquals(listOf(selected.id), chips.map { it.folderId })
        assertEquals(0, chips.single().trailingCount)
    }

    @Test fun unresolvedMemberFolderRemainsVisibleAndExplicitlyPending() {
        val memberFolder = ChatFolder("people", "People", "", order = 0, systemKind = null)
        val rule = ChatFolderRule(includeMemberPubkeys = setOf("peer"))
        val unresolvedItems = listOf(item("g1", unread = true, members = 0))
        val chips =
            chips(
                folders = listOf(memberFolder),
                activeItems = unresolvedItems,
                rules = mapOf(memberFolder.id to rule),
                pendingFolderIds = setOf(memberFolder.id),
            )
        assertTrue(memberBasedFolderPending(rule, unresolvedItems))
        assertEquals(listOf(memberFolder.id), chips.map { it.folderId })
        assertTrue(chips.single().pending)
        assertEquals(0, chips.single().trailingCount)
    }

    /** A folder that only filters loaded rows keeps its chip while those rows may be missing its chats (#6387). */
    @Test fun loadedRowFolderStaysVisibleWhileHeldRowsMayMissItsChats() {
        val people = ChatFolder("people", "People", "", order = 0, systemKind = null)
        val rules = mapOf(people.id to ChatFolderRule(includeMemberPubkeys = setOf("peer")))
        val loaded = listOf(item("g1", unread = false, members = 2))
        val partial = chips(listOf(people), loaded, rules = rules, partialFolderIds = setOf(people.id))
        assertEquals(listOf(people.id), partial.map { it.folderId })
        val complete = chips(listOf(people), loaded, rules = rules)
        assertTrue("every chat is held, so the empty folder hides", complete.isEmpty())
    }

    @Test fun archivedChipCountsItsUnread() {
        val chips =
            chips(
                folders = ChatFolderPreferences.systemFolders(),
                archivedItems =
                    listOf(
                        item("g3", unread = true, members = 2, archived = true),
                        item("g4", unread = false, members = 2, archived = true),
                    ),
            )
        val archived = chips.single { it.systemKind == SystemFolderKind.ARCHIVED }
        assertEquals(1, archived.trailingCount)
        assertTrue(chips.none { it.systemKind == SystemFolderKind.UNREAD })
    }

    @Test fun renamedDefaultCarriesItsStoredNameOntoTheChip() {
        val renamed =
            ChatFolderPreferences
                .systemFolders()
                .map { if (it.systemKind == SystemFolderKind.UNREAD) it.copy(name = "Catch up") else it }
        val chips = chips(folders = renamed, activeItems = listOf(item("g1", unread = true, members = 3)))
        assertEquals("Catch up", chips.first { it.systemKind == SystemFolderKind.UNREAD }.customLabel)
    }

    @Test fun editedDefaultRuleDrivesItsChipMembership() {
        // Groups default re-ruled to unread-only: it must follow the edited
        // rule, not a hardcoded kind branch.
        val rules =
            defaultRules() +
                (ChatFolderPreferences.SYSTEM_FOLDER_GROUPS_ID to ChatFolderRule(unreadOnly = true))
        val chips =
            chips(
                folders = ChatFolderPreferences.systemFolders(),
                activeItems = listOf(item("g1", unread = false, members = 3), item("g2", unread = true, members = 2)),
                rules = rules,
            )
        // g1 is the only group but is read — the re-ruled chip tracks unread
        // g2 instead.
        assertEquals(1, chips.first { it.systemKind == SystemFolderKind.GROUPS }.trailingCount)
    }

    // Wires the real rule evaluator in as the membership resolver, per folder
    // and against that folder's own source list — the same shape ChatsScreen
    // hands to the chip row.
    private fun chips(
        folders: List<ChatFolder>,
        activeItems: List<ChatListItem> = emptyList(),
        archivedItems: List<ChatListItem> = emptyList(),
        rules: Map<String, ChatFolderRule> = defaultRules(),
        manual: Map<String, Set<String>> = emptyMap(),
        pendingFolderIds: Set<String> = emptySet(),
        selectedFolderId: String? = null,
        partialFolderIds: Set<String> = emptySet(),
    ) = chatFolderChipModels(
        folders = folders,
        activeItems = activeItems,
        archivedItems = archivedItems,
        activeAccountIdHex = null,
        ruleOf = { rules[it] },
        membershipOf = { folderId ->
            val rule = rules[folderId]
            chatFolderChatIds(
                items = if (rule?.archivedOnly == true) archivedItems else activeItems,
                manualChatIds = manual[folderId].orEmpty(),
                rule = rule,
                activeAccountIdHex = null,
                isMuted = { false },
                displayTitle = { "" },
            )
        },
        pendingFolderIds = pendingFolderIds,
        selectedFolderId = selectedFolderId,
        partialFolderIds = partialFolderIds,
    )

    private fun defaultRules(): Map<String, ChatFolderRule> =
        ChatFolderPreferences.systemFolders().associate { folder ->
            folder.id to ChatFolderPreferences.defaultRuleFor(folder.systemKind!!)
        }

    private fun item(
        groupIdHex: String,
        unread: Boolean,
        members: Int,
        archived: Boolean = false,
    ): ChatListItem =
        ChatListItem(
            group = group(groupIdHex, archived),
            latest = null,
            otherMemberAccount = null,
            memberCount = members,
            memberSnapshot = null,
            projection = row(groupIdHex, unread, archived),
        )

    private fun row(
        groupIdHex: String,
        unread: Boolean,
        rowArchived: Boolean = false,
    ) = UiOtherFixtures.chatListRow(groupIdHex, "Group $groupIdHex").copy(
        archived = rowArchived,
        unreadCount = if (unread) 1uL else 0uL,
        hasUnread = unread,
        updatedAt = 1uL,
    )

    private fun group(
        id: String,
        archived: Boolean = false,
    ) = UiOtherFixtures.groupRecord(id, "nostr-$id").copy(
        endpoint = "endpoint-$id",
        encryptedMedia = encryptedMedia(),
        archived = archived,
    )

    private fun encryptedMedia() = UiOtherFixtures.encryptedMedia("https://blossom.primal.net")
}
