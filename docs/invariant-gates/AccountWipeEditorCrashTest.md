# AccountWipeEditorCrashTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AccountWipeEditorCrashTest.kt)

## Invariant

Sign Out & Wipe records the account's photo originals as owed before native removal. A process stopped at any later step deletes them once the account is confirmed absent, and settles the record only after they are gone. An account that native removal kept or refused to remove keeps its drafts and originals. The same holds when the wiped account was the only one.

## Owning primitive or boundary

`state/AccountWipeDeviceResidue.kt` `buildPreparedAccountWipeCleanup`, `state/AccountWipePrivateCleanup.kt` `retryAccountWipeCleanup`
