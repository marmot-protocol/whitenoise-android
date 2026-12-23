# FreshSweepCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/FreshSweepCoverageTest.kt)

## Invariant

Conversation-screen derivations are remembered by their real inputs, and media cache probes run off the composition thread.

## Owning primitive or boundary

`ui/conversation/ConversationScreen.kt`, its selectable-message projection in `ConversationSelectableMessages.kt`, and media composables
