# NotificationReplySavedAsDraftTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationReplySavedAsDraftTest.kt)

## Invariant

A queued notification reply known not to have been sent (because App Lock refused it or sending finally failed) ends up in its chat draft, even after process death or a failed save. It is never sent from the draft. If the process dies around the save of a queued reply, the text may appear twice, but it is never dropped. If a reply cannot be queued, the app saves it to the chat draft. The broadcast waits only a limited time for that save. A slow app start does not stop the save. The notification card is then restored, even when the save fails or the broadcast ends first, unless a newer message has already replaced it. If saved, the reply is never sent from the draft. If the save is not confirmed in time, the card says sending failed (or, while locked, unlocking is required). The save can still finish later and leave the text in the draft. If app start or the save fails, the app keeps the text in memory and tries again when the chat opens. That text is lost only if the process ends before a later try succeeds, or if the account is signed out or wiped first. A reply that is too long or contains a private key is not put in the draft.

## Owning primitive or boundary

Notification reply refusal and terminal failure
