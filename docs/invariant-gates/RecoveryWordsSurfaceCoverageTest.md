# RecoveryWordsSurfaceCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/RecoveryWordsSurfaceCoverageTest.kt)

## Invariant

History-backup recovery words are shown and typed only under `SecretSurfaceProtection` (accessibility-data-sensitive host view on API 34+, autofill opt-out) and the restore and confirm inputs are secure text fields that stay obscured.

## Owning primitive or boundary

`ui/settings/HistoryBackupsScreen.kt` `HistoryBackupsContent`, `ui/settings/HistoryBackupsSetup.kt` `RecoveryWordsInput`
