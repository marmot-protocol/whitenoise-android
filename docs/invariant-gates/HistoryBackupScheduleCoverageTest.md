# HistoryBackupScheduleCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/HistoryBackupScheduleCoverageTest.kt)

## Invariant

History backup periodic work is scheduled only after the first frame when at least one eligible signed-in account has backups enabled, cancels when all accounts have backups off or sign out (and immediately on last sign-out before first frame), captures post-bootstrap revision before retiring stale work, preserves the schedule on unknown inventory or transient setup/settings read failures while rereading failed onboarding state and retrying transient reads with bounded backoff, and invalidates on local toggles (including uninterruptible turn-off), linked-device updates, event-stream reconnects, runtime attach, external-signer registration, and setup-eligibility transitions.

## Owning primitive or boundary

`WhiteNoiseApplication.kt`, `state/HistoryBackupWorker.kt`, `state/AppStateHistoryBackups.kt`, `state/HistoryBackupConditions.kt`, `state/HistoryBackupsController.kt`, `state/NotificationEventNotices.kt`, `state/RetentionSyncSignals.kt`, `state/AppStateExternalSigners.kt`, `ui/onboarding/setup/AccountSetupCoordinator.kt`, `ui/onboarding/setup/AccountSetupBackupEligibility.kt`
