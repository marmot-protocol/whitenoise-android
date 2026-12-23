# ComposerEditLandingTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ComposerEditLandingTest.kt)

## Invariant

A single Arabic line reaches its measured position as the bubble moves, even when the preview and editor resolve different paragraph directions, and prefilled edit focus requests the keyboard on the first composition.

## Owning primitive or boundary

`ui/conversation/ComposerEditFlightAxes.kt` (`editTextOrigin`), `ui/conversation/composer/ComposerEditTextHandoff.kt` (`ComposerEditFocusEffect`)
