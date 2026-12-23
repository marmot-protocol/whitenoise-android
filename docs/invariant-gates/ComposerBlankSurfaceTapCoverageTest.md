# ComposerBlankSurfaceTapCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/ComposerBlankSurfaceTapCoverageTest.kt)

## Invariant

A short stationary tap on unused surface of an empty, typeable composer focuses the editor and requests the keyboard; the resize strip, holds, drags and every control target (including disabled ones) keep their own behavior.

## Owning primitive or boundary

`ui/conversation/composer/ComposerBlankSurfaceTap.kt` and `ComposerPill`
