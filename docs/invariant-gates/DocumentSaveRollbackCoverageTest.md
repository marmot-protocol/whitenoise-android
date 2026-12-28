# DocumentSaveRollbackCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/DocumentSaveRollbackCoverageTest.kt)

## Invariant

An attachment save checks source ownership and cancellation before each write. Once writing starts, a failed save restores an initially empty output to zero bytes when supported, preserving the original failure and source bytes. Another save to that URI waits through rollback.

## Owning primitive or boundary

`ui/conversation/media/DocumentSaveFallback.kt` and `ui/conversation/media/MediaStoreSave.kt`
