# RecipientSuggestionsAllChatsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/newchat/RecipientSuggestionsAllChatsTest.kt)

## Invariant

New message, Add members / Share user, and New group suggest people from every active chat of the current account. Live retained rows appear immediately, including when the chat list screen is hidden. One local read on open adds off-window chats. A burst of changes to off-window chats triggers one new read after it settles, and a local action triggers a read immediately. A failed off-window read leaves live retained rows intact. Archiving a retained row removes any contact exclusive to that chat. Existing direct chats continue to open by ID. A picker visit reads local recipient presentations independently of the shared profile cache. A picture from an older chat uses that chat’s live membership and the current account’s block list.

## Owning primitive or boundary

`rememberRecipientSuggestions` in `ui/chats/newchat/RecipientResolution.kt`
