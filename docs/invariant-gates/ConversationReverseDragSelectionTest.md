# ConversationReverseDragSelectionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationReverseDragSelectionTest.kt)

## Invariant

A held range drag suppresses composer/search IME return even before selecting a row, through crossing, empty release and cancellation.

## Owning primitive or boundary

`ui/conversation/ConversationScreen.kt`
