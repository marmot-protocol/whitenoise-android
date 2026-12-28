# ConversationRecipientConfirmationReplayTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ConversationRecipientConfirmationReplayTest.kt)

## Invariant

Native recipient confirmation settles its exact send across controller recreation and older pages; withdrawn evidence restores uncertainty, and reaction metadata alone never certifies delivery. An older page that is the first commit to carry an unconfirmed text or media send settles its pending bubble by the send's client token or MDK's accepted-pending id, so one bubble shows, and an older page never settles a pending bubble by matching content.

## Owning primitive or boundary

`state/ConversationController.kt` timeline subscription, paging and delivery projection, and `state/ConversationControllerProjection.kt` `upsertProjectedRecord`
