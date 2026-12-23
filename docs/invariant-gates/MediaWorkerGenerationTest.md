# MediaWorkerGenerationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/sandbox/MediaWorkerGenerationTest.kt)

## Invariant

Each still-image input with no declared domain runs in its own single-use worker generation; no such input reaches a generation while an earlier input-bearing one may live, late replies are refused, a failed replacement fails closed, and live generations stay within one plus the spare limit.

## Owning primitive or boundary

`media/sandbox/MediaWorkerPool.kt` and `media/sandbox/IsolatedMediaTransport.kt`
