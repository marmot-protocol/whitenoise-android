# AttachmentUserInitiatedDownloadRetryCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AttachmentUserInitiatedDownloadRetryCoverageTest.kt)

## Invariant

Android 14+ user-initiated attachment jobs share `AttachmentDownloadWorker`'s bounded transient retry policy with atomic generation-fenced intent state: one retryable failure while the run's interactive generation is live spends the durable transient retry budget, preserves interactive intent, records a `retrying` transfer outcome and calls `jobFinished(params, true)`; exhausted retries, terminal failures, non-retained bodies, revoked interactive intent and cancelled shared fetches clear interactive intent, reset the retry budget and call `jobFinished(params, false)`; cancellation cannot race retry consumption or leave a spent retry mark; `onStopJob` preemption and replaced runs never call `jobFinished`, burn the retry budget or pop a replacement's ledger token; completion callbacks run outside `AttachmentDownloadJobRuns`'s monitor lock; and `WhiteNoiseAppState.enqueueAttachmentDownload` / `AttachmentDownloadWorker.enqueue` atomically reset stale non-interactive retry marks on a fresh tap while preserving a spent retry on duplicate interactive taps.

## Owning primitive or boundary

`state/AttachmentUserInitiatedDownloadService.kt`, `state/AttachmentDownloadInteractiveState.kt`, `state/AttachmentDownloadJobRuns.kt`, `state/AttachmentTransferSummary.kt`, `state/AttachmentDownloadWorker.kt`, `state/AppState.kt`
