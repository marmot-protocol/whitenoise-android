# AnimatedDropdownMenuBackTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/design/AnimatedDropdownMenuBackTest.kt)

## Invariant

The keyboard-preserving menu handles Back and completes an outside tap that spans recomposition. Dismissal runs once with the current callback.

## Owning primitive or boundary

`ui/design/AnimatedDropdownMenu.kt`
