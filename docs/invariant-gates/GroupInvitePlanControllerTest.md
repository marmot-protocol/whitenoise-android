# GroupInvitePlanControllerTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/GroupInvitePlanControllerTest.kt)

## Invariant

After an invite commits its initial batch, the controller refreshes the roster before another group operation can acquire the commit lock. A held plan-card read still allows a chat send to reach its publisher while the invitation remains in flight.

## Owning primitive or boundary

`state/ConversationControllerMembership.kt` and `state/ConversationControllerInvitePlans.kt`
