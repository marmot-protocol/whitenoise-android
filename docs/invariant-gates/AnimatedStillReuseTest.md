# AnimatedStillReuseTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/AnimatedStillReuseTest.kt)

## Invariant

A picture kept from an animated file is shown at once when its row returns, and the row loads a missing file again under its own consent rules. When that load fails, the message, the album tile and the GIPHY card offer Retry over the picture. Only a tap starts another load after that.

## Owning primitive or boundary

`ui/conversation/media/KnownAnimationStill.kt`, `ImageLoadState.kt` (`animationNeedsTap`), `MediaImageBubbles.kt`, `RemoteGiphyMediaBubble.kt` and `ForegroundImageAutomaticAdmission.kt`
