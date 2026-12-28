# VideoTileCacheProbeReadinessTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/VideoTileCacheProbeReadinessTest.kt)

## Invariant

Video bubbles and grid tiles offer Download only after both the off-main host disk probe and MDK local-availability probe have answered and the materialization intent has absorbed the resulting policy, so sent or MDK-retained videos without a host disk copy never flash Download on any intermediate frame.

## Owning primitive or boundary

`rememberVideoTileLoadState` and `rememberVideoIntentAndTransfer` in `ui/conversation/media/MediaVideo.kt`, `rememberLocalAttachmentAvailability` in `ui/conversation/media/AttachmentDownloadPolicy.kt`
