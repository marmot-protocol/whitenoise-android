# ConversationDraftRestoreRemovalTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationDraftRestoreRemovalTest.kt)

## Invariant

Explicit visual removal fences the exact native attachment during restoration. Settlement reconciles the captured draft and keeps newer picker occurrences. A failed native write restores the retained attachment with a chat-scoped notice.

## Owning primitive or boundary

`ui/conversation/ConversationVisualDraftRemovals.kt` and `ui/conversation/ConversationDraftRestoration.kt`
