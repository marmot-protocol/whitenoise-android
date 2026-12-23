# GodComposableDecompositionCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/GodComposableDecompositionCoverageTest.kt)

## Invariant

Conversation and bubble UI live in named restart scopes, and media work lives outside screen composition.

## Owning primitive or boundary

`ui/conversation/ConversationScreen.kt` and `messages/MessageBubble.kt`
