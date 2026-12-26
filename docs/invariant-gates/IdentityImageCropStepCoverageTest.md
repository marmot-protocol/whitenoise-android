# IdentityImageCropStepCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/IdentityImageCropStepCoverageTest.kt)

## Invariant

Every adjustment the identity image crop's pinch and drag make can also be made one step at a time, without a gesture: zoom in and out, and move the picture left, right, up and down. Each step goes through the gestures' own clamps, so the zoom stays in range and the picture keeps covering the mask. A move goes the way its arrow points on screen under every quarter turn. A step is offered only while it would change the crop, and each step announces its result: the new zoom or the direction it moved. [`IdentityImageCropDialogTest`](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/IdentityImageCropDialogTest.kt) proves the steps are reachable through the visible controls alone and through the crop area's TalkBack actions, with 48 dp targets right to left at large font.

## Owning primitive or boundary

`IdentityImageCropStep`, `stepped` and `canStep` in `ui/common/IdentityImageCropControls.kt`, used by `IdentityImageCropControls` and `identityImageCropActions`
