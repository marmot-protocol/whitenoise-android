# NotificationReplySavedAsDraftTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationReplySavedAsDraftTest.kt)

## Invariant

A queued notification reply known not to have been sent (because App Lock refused it or sending finally failed) ends up in its chat draft, even after process death or a failed save. It is never sent from there. If the process dies around the save of a queued reply, the text may appear twice, but it is never dropped. If a reply could not be queued, one time-limited attempt is made to save it to the chat draft. Its card is then restored, even when the save fails or the broadcast ends first, unless a newer message has already replaced that card. If saved, the reply is never sent from the draft. If the save is not confirmed in time, the card says that sending failed (or, while locked, that unlocking is required), but the save can still finish later and leave the text in the draft. If the save fails or the process dies while saving, the text is lost. A reply that is too long or contains a private key is not put in the draft. The same applies to a reply with unconfirmed delivery.

## Owning primitive or boundary

Notification reply refusal and terminal failure
