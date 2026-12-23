# KeyboardSafePopupCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/design/KeyboardSafePopupCoverageTest.kt)

## Invariant

The keyboard-safe popup itself stays non-focusable and dismisses before the IME back callback. The message menu explicitly hides/restores the keyboard and anchors its lifted stack in the full-height system-bar-and-cutout-safe frame.

## Owning primitive or boundary

`ui/design` keyboard-safe popup
