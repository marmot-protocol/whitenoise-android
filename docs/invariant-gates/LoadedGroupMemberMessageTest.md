# LoadedGroupMemberMessageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/LoadedGroupMemberMessageTest.kt)

## Invariant

When a profile opens from a group's Members list, the "Last message" row under "In this group" shows that person's newest message in the first frame if the open chat already has it loaded, and the normal device search still confirms or replaces it. That first frame follows the same rules as the search: no deleted, hidden, expired, or blocked message, nothing from a chat the user left, nothing from another account, chat, or app session, and nothing when newer messages are not loaded. A removed message is dropped at once and never returns from memory. When the search is needed, the row keeps the same height while loading, when a message is found, when there is none, and when the search fails. Local message history stays readable with a cold or failed roster, and confirmed departure prevents reading it. A newly arrived eligible message from the same sender refreshes a settled preview.

## Owning primitive or boundary

`loadedLatestGroupMemberMessage` in `state/ProfileGroupLastMessageLookup.kt` and `ProfileGroupLastMessageController` in `ui/profile/ProfileGroupLastMessageController.kt`
