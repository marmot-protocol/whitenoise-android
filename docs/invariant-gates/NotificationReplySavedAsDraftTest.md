# NotificationReplySavedAsDraftTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationReplySavedAsDraftTest.kt)

## Invariant

A notification reply that is known not to be sent, because App Lock refused it or sending finally failed, ends in its chat's draft, also after process death or a failed save, and is never sent from there. If the process dies around the save, the text may appear twice, but it is never dropped. A reply that is too long, holds a private key or has unconfirmed delivery is not put in the draft.

## Owning primitive or boundary

Notification reply refusal and terminal failure
