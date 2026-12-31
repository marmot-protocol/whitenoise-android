# KnownNamesScreensTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/KnownNamesScreensTest.kt)

## Invariant

A person with an accepted direct chat gets no similar-name warning in the member list, New message, New group, the contact picker, and the invite preview, even when that chat is not among the loaded chats. The warning stays until the account's complete chat list has been read. Those screens and AI Agents each read the complete chat list once when opened. If the list does not say what kind of chat an entry is, the person counts only after the chat's members have been read and there are exactly two. A stranger with the same name keeps the warning. After a cold start, the stored names of older direct chat contacts (the first 1,000 in the list) are read from local storage without asking relays, so a stranger who copies one of those names gets the warning.

## Owning primitive or boundary

`rememberDirectChatPeers` in `ui/common/DirectChatPeers.kt`
