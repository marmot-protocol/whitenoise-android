# VideoUploadMetadataCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/VideoUploadMetadataCoverageTest.kt)

## Invariant

Every local video selection path (picker, Files, incoming share and prepared draft, in memory or staged to a file) hands only metadata-scrubbed bytes onward, and a video whose metadata cannot be removed is refused, never sent with its original bytes.

## Owning primitive or boundary

`media/VideoMetadataScrubber.kt`, `ui/conversation/media/VideoMetadataRemoval.kt` and the `ConversationAttachmentReader.kt` readers
