# GroupInviteClosedChatRefreshTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/GroupInviteClosedChatRefreshTest.kt)

## Invariant

An invite that finishes after its chat closed still refreshes the group's roster for Add to groups. An accepted invite is not offered again, even when its reply was lost, and is not reported as a failure. A rejected invite keeps its failure message and the group is offered again.

## Owning primitive or boundary

`state/ConversationControllerInvitePlans.kt` `refreshPlanInviteRoster` and `reconcileInviteReply`
