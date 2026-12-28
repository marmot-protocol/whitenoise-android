# SecondaryScreenBlockedAvatarFetchGuardTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/SecondaryScreenBlockedAvatarFetchGuardTest.kt)

## Invariant

Secondary screens (`BlockedUsersScreen` and `MessageDetailsScreen`) suppress remote avatar fetches for blocked identities, pending/unresolved invites, and embedded published fallbacks in private contact handles, while eligible unblocked identities continue loading normally.

## Owning primitive or boundary

`ui/settings/BlockedUsersScreen.kt`, `ui/chats/newchat/PersonRow.kt`, `ui/conversation/messages/MessageDetailsScreen.kt`, `ui/conversation/messages/MessageBubbleOverlays.kt`, `ui/conversation/ConversationScreen.kt`
