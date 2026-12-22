package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate for #5804: Chats and Search paths must keep search-option gating wired, short-circuit empty search
 * chat lookups, avoid profile subscriptions on non-title departed folder rules, and reuse account-wide unread
 * snapshots across folder switches and search close.
 */
class ChatsAndSearchHotPathCoverageTest {
    private val root = "src/main/java/dev/ipf/whitenoise/android"

    /** The chat-list options pass globalSearchState to both projection and member-snapshot effects. */
    @Test
    fun chatsAndConversationSearchKeepOptionsGated() {
        val chatListOptions =
            appModuleSource("$root/ui/chats/GlobalSearchOptions.kt")
                .functionBody("rememberChatListSearchFilterOptions")
        val optionsCall =
            chatListOptions
                .substringAfter("rememberGlobalSearchFilterOptions(")
                .substringBefore("GlobalSearchOptionEffects(")
        val effectsCall = chatListOptions.substringAfter("GlobalSearchOptionEffects(")
        assertTrue(
            "Chat-list options must pass state = globalSearchState to rememberGlobalSearchFilterOptions",
            "state = globalSearchState" in optionsCall,
        )
        assertTrue(
            "Chat-list options must pass state = globalSearchState to GlobalSearchOptionEffects",
            "state = globalSearchState" in effectsCall,
        )

        val convSearch = appModuleSource("$root/ui/conversation/ConversationSearchFilters.kt")
        val controls = convSearch.functionBody("rememberConversationSearchControls")
        assertTrue(
            "ConversationSearchFilters must gate preset-only in-chat search with needsConversationSearchFilterOptions",
            "needsConversationSearchFilterOptions(state, chat.id)" in controls,
        )
        assertTrue(
            "ConversationSearchFilters must omit state when needsOptions is false",
            "state = state.takeIf { needsOptions }" in controls,
        )
    }

    /** Empty search chat lookups return immediately without scanning all chats. */
    @Test
    fun emptySearchChatLookupsShortCircuit() {
        val session = appModuleSource("$root/ui/chats/GlobalAttachmentLibrarySession.kt")
        val searchChats = session.functionBody("rememberSearchChats")
        assertTrue(
            "rememberSearchChats must short-circuit when groupIds is empty",
            "if (groupIds.isEmpty()) return emptyList()" in searchChats,
        )
        assertTrue(
            "rememberSearchChats must scope window rows to requested groupIds",
            "window.filter {" in searchChats,
        )
    }

    /** Departed folder membership reads profileRevisionForCompose only for title-matching rules. */
    @Test
    fun departedFolderMembershipGatesProfileRevisionAndCachesMutedSet() {
        val membership = appModuleSource("$root/state/ChatFolderMembership.kt")
        val native = membership.functionBody("nativeFolderMembership")
        assertTrue(
            "nativeFolderMembership must check referencesDisplayTitle() before profileRevisionForCompose",
            "if (rule.referencesDisplayTitle()) profileRevisionForCompose else null" in native,
        )
        val departed = membership.functionBody("departedFolderMatches")
        assertTrue(
            "departedFolderMatches must precompute mutedIds once instead of scanning linearly",
            "val mutedIds =" in departed && "it in mutedIds" in departed,
        )
    }

    /** Unread snapshot persists across folder switches instead of keying on selectedFolderId. */
    @Test
    fun unreadSnapshotReusesAccountWideReadAcrossFolderSwitches() {
        val unread = appModuleSource("$root/ui/chats/ChatListUnreadFilter.kt")
        val rememberFilter = unread.functionBody("rememberChatListUnreadFilter")
        assertFalse(
            "rememberChatListUnreadFilter must not discard ChatListUnreadSnapshot on selectedFolderId change",
            "remember(controller, selectedFolderId)" in rememberFilter,
        )
        assertTrue(
            "rememberChatListUnreadFilter must key ChatListUnreadSnapshot on controller",
            "remember(controller)" in rememberFilter,
        )
        assertTrue(
            "ChatListUnreadSnapshot must reuse closed snapshots across folder switches",
            "tryReuseExistingSnapshot(" in unread,
        )
    }
}
