# InviteDeclineProgressTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/InviteDeclineProgressTest.kt)

## Invariant

Declining an invitation shows progress on Decline alone from the tap, closes the page and hides the row once no question is left, and never waits for MDK to do so. A decline that fails, or a question MDK raises later, brings the same row back with its unread state. A newer invitation to the same group is neither hidden nor declined and keeps its notification. An invitation accepted on another device is not left.

## Owning primitive or boundary

`PendingInviteDeclines` in `state/PendingInviteDeclines.kt` and `declineInviteWithConsent` in `state/ConversationControllerInvite.kt`
