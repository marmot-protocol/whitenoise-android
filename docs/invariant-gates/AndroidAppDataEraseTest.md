# AndroidAppDataEraseTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AndroidAppDataEraseTest.kt)

## Invariant

Android-owned surfaces are cleared before storage, and unmarked clipboard contents are preserved.

## Owning primitive or boundary

`state/AndroidAppDataErase.kt`, `ui/common/Clipboard.kt`
