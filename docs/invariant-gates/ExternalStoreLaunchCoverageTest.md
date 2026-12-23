# ExternalStoreLaunchCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/core/ExternalStoreLaunchCoverageTest.kt)

## Invariant

Every external store listing launch (dictation provider install, voice-message transcript provider install, Offline Translator acquisition, and app-update Zapstore listing) routes through the shared `ExternalStoreLauncher` helper, and no other production source builds its own store-listing intent.

## Owning primitive or boundary

`core/ExternalStoreLauncher.kt`
