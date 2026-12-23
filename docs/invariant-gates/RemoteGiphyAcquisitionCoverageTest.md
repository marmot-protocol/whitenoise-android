# RemoteGiphyAcquisitionCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/RemoteGiphyAcquisitionCoverageTest.kt)

## Invariant

GIPHY rows share bounded, owner-scoped byte acquisition with live consent, cache rechecks and subscriber cancellation; decoded presentations remain row-owned.

## Owning primitive or boundary

`ui/conversation/media/RemoteGiphyAcquisition.kt` and `RemoteGiphyMediaBubble.kt`
