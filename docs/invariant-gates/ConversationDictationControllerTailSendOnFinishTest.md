# ConversationDictationControllerTailSendOnFinishTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationControllerTailSendOnFinishTest.kt)

## Invariant

Dictation Send translates the exact final draft once and retains the source if translation fails or the origin changes.

## Owning primitive or boundary

`audio/ConversationDictationControllerDelivery.kt`
