# ConversationSearchSessionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationSearchSessionTest.kt)

## Invariant

Opening in-chat search saves the reading position, and only the close that ends the open session starts the return to it. A retained bookmark returns while unrelated automatic paging is in flight. An evicted bookmark waits for the page and rechecks the row before requesting another, while a repeated close keeps the pending return. A newer search session or reader scroll supersedes it and stops further pages. A new search target waits for the previous return to unwind before loading.

## Owning primitive or boundary

`openSearchSession`, `closeSearchSession` and `launchSearchTarget` in `ui/conversation/ConversationNavigationState.kt`, and `pageBackForSearchReturn` in `ui/conversation/ConversationSearchSession.kt`
