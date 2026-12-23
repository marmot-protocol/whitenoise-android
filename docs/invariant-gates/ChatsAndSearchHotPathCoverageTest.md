# ChatsAndSearchHotPathCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatsAndSearchHotPathCoverageTest.kt)

## Invariant

`rememberChatListSearchFilterOptions` passes `globalSearchState` to the option projection and member-snapshot effects, preset-only in-chat search skips all-chat option projections until a Chat/Sender picker or extra filter opens, `rememberSearchChats` short-circuits empty group IDs and scopes window rows to requested IDs, `nativeFolderMembership` reads `profileRevisionForCompose` only for title-matching rules while precomputing `mutedIds` once in `departedFolderMatches`, and `ChatListUnreadSnapshot` persists across folder switches and search round trips while clearing participant roster readiness when switching folders.

## Owning primitive or boundary

`ui/chats/GlobalSearchOptions.kt`, `ui/conversation/ConversationSearchFilters.kt`, `ui/chats/GlobalAttachmentLibrarySession.kt`, `core/ChatFolderRules.kt`, `state/ChatFolderMembership.kt`, `ui/chats/ChatListUnreadFilter.kt`
