# BatchDeleteControllerCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/BatchDeleteControllerCoverageTest.kt)

## Invariant

Batch delete keeps per-item results for its retry state, and that state and its submission guard are scoped to the conversation owner. Delete authorization and rollback are exercised by `ConversationDeleteForEveryoneTest`.

## Owning primitive or boundary

Conversation controller delete path and `ui/navigation/MainShell.kt` batch state
