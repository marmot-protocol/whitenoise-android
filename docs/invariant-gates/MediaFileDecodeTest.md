# MediaFileDecodeTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/sandbox/MediaFileDecodeTest.kt)

## Invariant

A still image the app holds as a file is digested before admission and opened read-only only once its request holds its domain's worker, so a request waiting for a worker holds no descriptor for it; it is refused before any worker starts when empty, missing or over the input limit, and after a failed decode its content stays under the session's 60-second refusal cooldown even under a new file name; a decoder bound before an account reset refuses its file rather than reach a later session's worker.

## Owning primitive or boundary

`media/sandbox/IsolatedMediaTransport.kt` `fileDecoder` and `request`, `media/sandbox/MediaRequestSource.kt` `MediaFileSource`
