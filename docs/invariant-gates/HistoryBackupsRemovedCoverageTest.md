# HistoryBackupsRemovedCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/HistoryBackupsRemovedCoverageTest.kt)

## Invariant

No shipped source set names an MDK backup, recovery-word or restore function, including any backup function a later MarmotKit adds. MDK admits no background backup until its host reports Wi-Fi and charging, so the app uploads no history backup, even for an account that turned backups on in an earlier version (#6247). `PeriodicWorkScheduleReconcilerTest` and `WorkManagerStartupInitializationTest` cover cancelling the work those versions scheduled.

## Owning primitive or boundary

Production Kotlin source sets under `app/src`, `state/PeriodicWorkScheduleReconciler.kt` `cancelRetiredPeriodicWork`, `WhiteNoiseApplication.kt` `ensurePeriodicWorkScheduled`
