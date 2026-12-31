# KnownNamesScreensTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/KnownNamesScreensTest.kt)

## Invariant

A person with an accepted direct chat gets no similar-name warning in the member list, New message, New group, the contact picker and the invite preview, also when that chat is not among the loaded chats. The warning stays until the account's complete chat list has been read. A stranger with the same name keeps it.

## Owning primitive or boundary

`rememberDirectChatPeers` in `ui/common/DirectChatPeers.kt`
