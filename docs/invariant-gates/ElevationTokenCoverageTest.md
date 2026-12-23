# ElevationTokenCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/theme/ElevationTokenCoverageTest.kt)

## Invariant

Feature code takes every shadow and tonal elevation from one scale on Material 3's levels, never a literal. Floating controls and FABs share one elevation at rest and pressed, except the chat list's new-message pen, which stays flat by the owner's decision so its morph into the composer casts no shadow. The test checks only that no elevation literal remains outside `ui/theme`.

## Owning primitive or boundary

`WhiteNoiseElevation` and `floatingControlFabElevation` in `ui/theme/WhiteNoiseElevation.kt`
