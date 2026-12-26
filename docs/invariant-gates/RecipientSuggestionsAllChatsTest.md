# RecipientSuggestionsAllChatsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/newchat/RecipientSuggestionsAllChatsTest.kt)

## Invariant

New message, Add members / Share user (contact picker), and New group suggest people from every non-archived chat of the current account, not only from chats the chat list has loaded. People from loaded chats appear at once, and people from older chats join when one local read finishes; that read happens once while the screen is open. If that read fails, the people from loaded chats stay. Picking a person from an older direct chat uses the normal lookup so the existing chat opens.

## Owning primitive or boundary

`rememberRecipientCandidates` in `ui/chats/newchat/RecipientResolution.kt`
