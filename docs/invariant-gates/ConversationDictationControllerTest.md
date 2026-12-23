# ConversationDictationControllerTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationControllerTest.kt)

## Invariant

Native microphone recovery dispatches once, ignores synthetic resume, waits for actual grant/resume/unlock, and releases the exact request on cancellation, background or replacement. Settings recovery preserves the current draft; a still-blocked return consumes recovery before lock gating.

## Owning primitive or boundary

`audio/ConversationDictationController.kt` settings return
