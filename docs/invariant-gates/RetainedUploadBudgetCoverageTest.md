# RetainedUploadBudgetCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/RetainedUploadBudgetCoverageTest.kt)

## Invariant

Retained in-memory upload bytes stay within the per-conversation cap and one process-wide cap of two conversation queues. Every retained upload queue reports its puts to the shared budget, which moves the least recently used settled sends into private staged files before it evicts anything, and never spills or evicts a send a queued or running job or MDK acceptance still owns. A spilled send retries with identical bytes, spilled snapshots stay within their own disk ceiling, and their files are released once on conversation eviction or account wipe.

## Owning primitive or boundary

`state/RetainedUploadBudget.kt`, `state/RetainedUploadSpill.kt`, `state/RetainedConversationStates.kt` `ConversationSendState`
