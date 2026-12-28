# InviteFirstMessageNativeDeviceTest

[Test](../../app/src/androidTest/java/dev/ipf/whitenoise/android/state/InviteFirstMessageNativeDeviceTest.kt)

## Invariant

With real MLS, a relay and native storage, the one message an inviter sends before Join, just after Join or while the invitee was offline reaches the invitee's native store and the conversation that stayed open across Join, once and in order, with no further incoming message; the invitee's own reply does not replace or reorder it. The same holds when the relay answers the invitee's history query seconds after Join, including across a return to the foreground.

## Owning primitive or boundary

`state/ConversationControllerInviteAcceptance.kt` `acceptInvite`, `state/ConversationController.kt` `runTimelineSubscriptionPipeline` and the MarmotKit conversation window
