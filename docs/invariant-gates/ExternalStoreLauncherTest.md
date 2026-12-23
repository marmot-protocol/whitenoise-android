# ExternalStoreLauncherTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/core/ExternalStoreLauncherTest.kt)

## Invariant

Every intent the shared launcher builds, store app, browser and release fallback alike, carries `Intent.FLAG_ACTIVITY_NEW_TASK`, and the dictation, Offline Translator and app-update routes only ever launch such intents.

## Owning primitive or boundary

`core/ExternalStoreLauncher.kt`
