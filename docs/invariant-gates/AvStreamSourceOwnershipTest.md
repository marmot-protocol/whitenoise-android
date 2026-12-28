# AvStreamSourceOwnershipTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/sandbox/AvStreamSourceOwnershipTest.kt)

## Invariant

Once the worker process for a closed audio or video stream is confirmed gone and unbound, the slot is released as soon as the last source cleanup ends, without waiting for the next delayed check. The slot is kept while the process may still exist, or while a source close is unfinished or has failed.

## Owning primitive or boundary

`media/sandbox/IsolatedAvStream.kt` (`finishIfPossible`), `media/sandbox/MediaSourceAccess.kt` (`onCleanupFinished`)
