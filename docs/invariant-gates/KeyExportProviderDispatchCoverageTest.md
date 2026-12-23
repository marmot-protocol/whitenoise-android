# KeyExportProviderDispatchCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/KeyExportProviderDispatchCoverageTest.kt)

## Invariant

A key export opens, writes, flushes and closes the picked document off the main thread; provider failure reaches only the screen still waiting for it, and stop, sign-out, wipe or dispose drop a queued or late result.

## Owning primitive or boundary

`writeKeyExport` in `ui/settings/KeyExportWrite.kt`, called through the save operation in `ui/settings/AccountKeysScreen.kt`
