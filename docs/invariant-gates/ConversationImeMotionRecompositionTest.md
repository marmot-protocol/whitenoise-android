# ConversationImeMotionRecompositionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationImeMotionRecompositionTest.kt)

## Invariant

Keyboard animation frames move the live inset without recomposing the composer or transcript host. The inline emoji grid changes height in both directions while the composer stays out of composition during intermediate frames.

## Owning primitive or boundary

`ConversationScreen`, `ComposerBar` and `ComposerMeasuredHeight`
