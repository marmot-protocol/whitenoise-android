# ConversationRecipientConfirmationReplayTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ConversationRecipientConfirmationReplayTest.kt)

## Invariant

Native recipient confirmation settles its exact send across controller recreation and older pages; withdrawn evidence restores uncertainty, and reaction metadata alone never certifies delivery.

## Owning primitive or boundary

`state/ConversationController.kt` timeline subscription, paging and delivery projection
