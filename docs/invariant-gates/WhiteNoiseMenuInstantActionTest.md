# WhiteNoiseMenuInstantActionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/WhiteNoiseMenuInstantActionTest.kt)

## Invariant

A menu row's action runs on the tap, exactly once, while the menu still animates out; a tap on a row of a menu that is still growing is delivered.

## Owning primitive or boundary

`ui/common/WhiteNoiseMenus.kt` and `ui/design/PopupSurfaceMotion.kt`
