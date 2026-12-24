# DraftProviderStallCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/DraftProviderStallCoverageTest.kt)

## Invariant

Draft preparation, staging, restore, send fallback, PDF inspection, preview metadata, in-memory media reads, collection launch and recovery, and Send's early-photo classification, planning and copy never hold `preparationMutex`, `commitMutex` or `withStoredDraftAdmission` across untrusted `ContentResolver` reads. Every provider read runs on a detached real-time stall watchdog (`runBoundedProviderRead`) with isolated abort and local-cleanup pools, atomic per-authority active and abandoned quotas (`ProviderWorkerBudget`), independent visual and document lane permits and per-lane pending-commit byte budgets. Removing a stalled pick or switching accounts or inputs cancels its in-flight preparation synchronously, so Send unlocks at once. `ConversationDraftProviderStallTest`, `ConversationDraftProviderStallRegressionTest` and `ConversationProviderStallRound2Test` to `ConversationProviderStallRound4Test` exercise real stalled `ContentProvider` behavior end to end (#5847).

## Owning primitive or boundary

`ui/conversation/media/ProviderReadWatchdog.kt` and `ui/conversation/media/ProviderWorkerBudget.kt`, used by `ConversationMediaDraftExecution.kt`, `ConversationMediaDraftPreparation.kt`, `ConversationAttachmentReader.kt`, `EarlyPhotoProviderReads.kt` and `media/editor/PhotoDraftStagerProviderReads.kt`
