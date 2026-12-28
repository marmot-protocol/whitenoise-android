# ConversationAnchoringSourceCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ConversationAnchoringSourceCoverageTest.kt)

## Invariant

Conversation anchoring state follows the current controller, the read anchor follows the unobstructed viewport, the entry unread line starts from the live chat-list row, and the drag-selection endpoint is read after its edge scroll. Edge direction and drag inputs are exercised by `ConversationReverseDragSelectionTest`.

## Owning primitive or boundary

`ui/conversation/ConversationScreen.kt` anchoring holders
