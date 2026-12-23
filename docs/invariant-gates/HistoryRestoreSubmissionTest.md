# HistoryRestoreSubmissionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/HistoryRestoreSubmissionTest.kt)

## Invariant

The Restore history button submits a current 24-word or legacy 12-word phrase exactly as typed, once per tap, whatever the spacing, line breaks or capitals; every other word count and any running action keep it disabled. MarmotKit validates the words themselves.

## Owning primitive or boundary

`ui/settings/HistoryBackupsScreen.kt` `HistoryRestoreGroup` and `hasRestorableWordCount`
