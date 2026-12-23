# HistoryRestoreWatchReconnectCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/HistoryRestoreWatchReconnectCoverageTest.kt)

## Invariant

`HistoryBackupsController.watchRestore` reconnects across transient stream EOFs and errors using bounded exponential backoff while `current()` holds, resets backoff only on live updates (never snapshot-only reconnects or increasing idle revisions), keeps retrying at the capped delay while a restore is running and stops after `WATCH_RESTORE_MAX_RETRIES` when idle or finished, reconciles worker-restart `IDLE`/lower-revision resets (including re-reading the current worker when an opening snapshot conflicts with a concurrent restore read or start) while rejecting delayed old-client reads, stops immediately on close, retirement, cancellation, or `Unavailable` settings, and `refresh` / `beginRestore` reload or apply restore state and wake or re-arm watching without duplicating an active stream while `NativeHistoryBackupsAccess.followRestore` closes its native watch on every exit.

## Owning primitive or boundary

`state/HistoryBackupsController.kt` `watchRestore`, `refresh`, `beginRestore`, `cancelRestore`, `state/HistoryBackups.kt` `followRestore`, and `state/AppStateHistoryBackups.kt` `NativeHistoryBackupsAccess.followRestore`
