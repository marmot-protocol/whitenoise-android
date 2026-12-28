# ComposerInputConnectionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/ComposerInputConnectionTest.kt)

## Invariant

A backward keyboard selection entering a mention preserves the IME's exact backing range so Gboard does not reset its input context on release, maps the entire mention chip as highlighted visually, widens committed deletions and replacements across the whole chip, and keeps normal touch/caret clamping and reversal intact.

## Owning primitive or boundary

`ui/conversation/composer/ComposerImeSelection.kt`, `ComposerInputConnection.kt`, `ComposerTextEditing.kt` and `ComposerVisualTransformation.kt`
