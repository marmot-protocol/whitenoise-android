# ConversationNostrCardAnchorStabilityTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationNostrCardAnchorStabilityTest.kt)

## Invariant

Refreshing a cached event card moves no transcript row, and resolving a never-seen card above the reading anchor moves neither the anchor nor the rows below the card.

## Owning primitive or boundary

Event cards inside the reversed conversation transcript
