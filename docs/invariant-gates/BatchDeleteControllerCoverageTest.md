# BatchDeleteControllerCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/BatchDeleteControllerCoverageTest.kt)

## Invariant

Batch deletion closes confirmation before background execution, keeps per-item results, and retains retry state and its submission guard for the bound conversation. `ConversationDeleteForEveryoneTest` exercises the pre-send presentation, per-item rollback, authorization, and continuing after navigation. A runtime fence elsewhere preserves media cleanup for a confirmed delete and keeps a roster-blocked item retryable without replaying a dispatched item whose outcome is unknown.

## Owning primitive or boundary

Conversation controller delete path and `ui/navigation/MainShell.kt` batch state
