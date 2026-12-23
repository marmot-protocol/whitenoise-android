# ConversationVisibleReadBackNavigationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ConversationVisibleReadBackNavigationTest.kt)

## Invariant

Admitted visible mark-read commits survive Back navigation on `mutationsScope` with a presentation-only chat-list read overlay that clears unread counts only on exact tail message-ID match, projects `canMarkUnread` cleanly while in flight, captures the notification dismissal cutoff before Back, preserves MDK's cross-epoch unread and mention fields on settlement, rolls back on genuine native failure, serializes explicit Mark unread behind in-flight visible reads, avoids reinserting evicted/removed chats, and fences native execution and folds across runtime replacements and account switches (#5602).

## Owning primitive or boundary

`state/ConversationControllerReadState.kt` `submitVisibleReadUpTo`, `state/ChatListReadState.kt`, `state/ChatListOptimisticReadOverlay.kt`, `state/AttachedChatListReadOverlay.kt`, `state/AttachedChatList.kt`, `state/ChatListRowProjector.kt`, `state/ChatsControllerActions.kt`
