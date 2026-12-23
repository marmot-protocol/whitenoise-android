# SheetTerminalMotionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/SheetTerminalMotionTest.kt)

## Invariant

Accepted sheet actions wait for actual Material Hidden, commit once, respect busy veto and retire on owner replacement.

## Owning primitive or boundary

`ui/common/SheetTerminalMotion.kt`
