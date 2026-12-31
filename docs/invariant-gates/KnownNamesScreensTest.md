# KnownNamesScreensTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/KnownNamesScreensTest.kt)

## Invariant

A person with an accepted direct chat gets no similar-name warning in the member list, New message, New group, the contact picker, the invite preview, and the profile sheet, even when that chat is not among the loaded chats. The warning stays until the account's complete chat list has been read. Those screens and AI Agents, which also shows the warning, each read the complete chat list once when opened. When a chat outside the loaded rows changes, such as when it is left on another device, each of these screens reads the complete list again. That includes an open profile. If the list does not say what kind of chat an entry is, the person counts only after the chat's members have been read and there are exactly two. Members are read from local storage for loaded chats as well as others, even while the chat list is hidden. A stranger with the same name keeps the warning. After a cold start, the stored names of older direct chat contacts (the first 1,000 in chat list order) are read from local storage without asking relays, so a stranger who copies one of those names gets the warning. In the pickers, the similar-name check includes a stranger's stored name that only the picker has read. When a stored contact name cannot be read, the next screen that needs the name reads it again. Those name reads belong to the screen. They stop when it closes, do not delay names of people on screen, and arrive in batches. [AccountWideRosterRefreshTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/profile/AccountWideRosterRefreshTest.kt) verifies that after a new read of the complete chat list, group lists ask again for members they could not read. [DirectChatPeersTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/DirectChatPeersTest.kt) proves who counts as known and how stored names are read.

## Owning primitive or boundary

`rememberDirectChatPeers` in `ui/common/DirectChatPeers.kt`
