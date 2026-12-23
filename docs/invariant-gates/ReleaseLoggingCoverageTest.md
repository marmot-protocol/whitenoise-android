# ReleaseLoggingCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ReleaseLoggingCoverageTest.kt)

## Invariant

Release builds strip `Log.v` and `Log.d`, and the dictation and group-creation diagnostics write to Logcat in release builds only while local diagnostics are on.

## Owning primitive or boundary

`app/proguard-rules.pro`, `audio/DictationDiagnostics.kt` and `diagnostics/DmCreationDiagnostics.kt` `record`
