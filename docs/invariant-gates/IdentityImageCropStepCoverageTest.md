# IdentityImageCropStepCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/IdentityImageCropStepCoverageTest.kt)

## Invariant

Every adjustment the identity image crop's pinch and drag make can also be made one step at a time, without a gesture: zoom in and out, and move the picture left, right, up and down. Each step goes through the gestures' own clamps, so the zoom stays in range and the picture keeps covering the mask. On a small picture the zoom stops where the square still has the pixels the renderer needs (`minimumCropPixels`), so every crop a step or a pinch can reach publishes through Done. A move goes the way its arrow points on screen under every quarter turn. A step is offered, applied and announced only when it would change what the mask shows, so a move that would only pull back a focus left past the edge by zooming out is no step. Each step announces its result: the new zoom or the direction it moved. [`IdentityImageCropDialogTest`](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/IdentityImageCropDialogTest.kt) proves the steps are reachable through the visible controls alone and through the crop area's TalkBack actions, with 48 dp targets right to left at large font.

## Owning primitive or boundary

`IdentityImageCropStep`, `stepped`, `steppedOrNull` and `canStep` in `ui/common/IdentityImageCropStep.kt`, used by `IdentityImageCropControls`, `identityImageCropActions` and the dialog's step handler. The zoom limit is `identityImageMaxZoom` in `media/IdentityImageCrop.kt`, built on the renderer's `minimumCropPixels`
