# ChatListActionCompletionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatListActionCompletionTest.kt)

## Invariant

A mute or unmute chosen in chat details is still sent after the user switches account or another account is wiped. Only signing out or wiping the chat's own account drops it, and a late result never changes the account now shown.

## Owning primitive or boundary

`AppStateConversationMuteCommands.submitMuteCommand`
