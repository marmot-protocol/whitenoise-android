package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.whitenoise.android.core.SmartFolderAccountFacts
import dev.ipf.whitenoise.android.state.ChatFolder
import dev.ipf.whitenoise.android.state.ChatFolderPreferences
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.LoadedFolderCount
import dev.ipf.whitenoise.android.state.LoadedFolderInput
import dev.ipf.whitenoise.android.state.LoadedFolderRows
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.SystemFolderKind
import dev.ipf.whitenoise.android.state.count
import dev.ipf.whitenoise.android.state.memberBasedFolderPending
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
        val roster = GroupMemberSnapshot(listOf(StateRecords.groupMember("other")))
        val loaded = listOf(item("g1", unread = false, members = 2).copy(memberSnapshot = roster))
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

    /** A folder nobody counted yet stays out of the row, unless it shows while empty, is selected or may miss chats. */
    @Test fun uncountedFoldersNeverShowOnlyToLeave() {
        val plain = ChatFolder("plain", "Plain", "", order = 0, systemKind = null)
        val kept = ChatFolder("kept", "Kept", "", order = 1, systemKind = null, showWhenEmpty = true)
        val folders = listOf(plain, kept)
        val shown = { selected: String?, partial: Set<String> ->
            chatFolderChipModels(
                folders = folders,
                activeChatsHeld = true,
                ruleOf = { null },
                countOf = { null },
                selectedFolderId = selected,
                partialFolderIds = partial,
            ).map { it.folderId }
        }
        assertEquals(listOf("kept"), shown(null, emptySet()))
        assertEquals(listOf("plain", "kept"), shown("plain", emptySet()))
        assertEquals(listOf("plain", "kept"), shown(null, setOf("plain")))
    }

    /** A first page without the folder's chats proves nothing about the rest, a whole count without them does. */
    @Test fun aFolderStaysWhileOnlyTheFirstPageIsCounted() {
        val folder = ChatFolder("people", "People", "", order = 0, systemKind = null)
        val shown = { count: LoadedFolderCount ->
            chatFolderChipModels(listOf(folder), activeChatsHeld = true, ruleOf = { null }, countOf = { count })
        }
        assertEquals(1, shown(LoadedFolderCount(0, 0, lowerBound = true, firstPageOnly = true)).size)
        assertTrue(shown(LoadedFolderCount(0, 0)).isEmpty())
    }

    /** The unfiltered Chats folder holds every active chat, so its chip needs no count to show on the first frame. */
    @Test fun unfilteredChatsFolderShowsBeforeItsFirstCount() {
        val rules = defaultRules()
        val shown = { activeChatsHeld: Boolean ->
            chatFolderChipModels(
                folders = ChatFolderPreferences.systemFolders().map { it.copy(showWhenEmpty = false) },
                activeChatsHeld = activeChatsHeld,
                ruleOf = { rules[it] },
                countOf = { null },
            ).map { it.systemKind }
        }
        assertEquals(listOf(SystemFolderKind.CHATS), shown(true))
        assertTrue(shown(false).isEmpty())
    }

    /** MarmotKit's count stands as it is, whatever the loaded rows hold. */
    @Test fun nativeCountIgnoresLoadedRows() {
        val native = LoadedFolderCount(chats = 300, unread = 7)
        val rows = LoadedFolderRows(listOf(item("g1", unread = true, members = 2)), emptyList(), accountIdHex = null)
        val input = input(rows, ChatFolderRule(includeAll = true), emptySet()).copy(native = native)
        assertEquals(native, input.count { "" })
    }

    /** Rows the unread filter narrowed decide which chats match, and only those among the held rows are counted. */
    @Test fun narrowedRowsCountOnlyTheirMatchesAmongHeldRows() {
        val unread = item("g1", unread = true, members = 2)
        val held = listOf(unread, item("g2", unread = false, members = 2))
        val narrowed = listOf(unread, item("off-window", unread = true, members = 2))
        val rows = LoadedFolderRows(narrowed, emptyList(), null, countedActive = held, countedArchived = emptyList())
        val count = input(rows, ChatFolderRule(includeAll = true), emptySet()).count { "" }
        assertEquals(LoadedFolderCount(chats = 1, unread = 1), count)
    }

    /** The chips over loaded rows, each folder counted by the evaluator the worker runs. */
    private fun chips(
        folders: List<ChatFolder>,
        activeItems: List<ChatListItem> = emptyList(),
        archivedItems: List<ChatListItem> = emptyList(),
        rules: Map<String, ChatFolderRule> = defaultRules(),
        manual: Map<String, Set<String>> = emptyMap(),
        selectedFolderId: String? = null,
        partialFolderIds: Set<String> = emptySet(),
    ): List<ChatFolderChipModel> {
        val rows = LoadedFolderRows(activeItems, archivedItems, accountIdHex = null)
        return chatFolderChipModels(
            folders = folders,
            activeChatsHeld = activeItems.isNotEmpty(),
            ruleOf = { rules[it] },
            countOf = { id -> input(rows, rules[id], manual[id].orEmpty()).count { "" } },
            selectedFolderId = selectedFolderId,
            partialFolderIds = partialFolderIds,
        )
    }

    /** One folder's captured inputs over [rows]. */
    private fun input(
        rows: LoadedFolderRows,
        rule: ChatFolderRule?,
        manualChatIds: Set<String>,
    ) = LoadedFolderInput(rows, rule, manualChatIds, emptySet(), SmartFolderAccountFacts.UNKNOWN)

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
