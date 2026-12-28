# EraseAllAppDataTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/EraseAllAppDataTest.kt)

## Invariant

A fresh account read must confirm that every account is gone before Android clears local data. Device cleanup waits for window focus and retains a pending erase while deferred. After restart, unfinished or uncertain relay cleanup waits for Finish erasing. A retry preserves earlier relay failures.

## Owning primitive or boundary

`state/AndroidAppDataErase.kt`, `state/EraseAllAppData.kt`, `state/PendingEraseCleanup.kt`, `ui/settings/EraseAllAppData.kt`
