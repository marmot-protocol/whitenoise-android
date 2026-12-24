# GroupRosterAccountEventsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/GroupRosterAccountEventsTest.kt)

## Invariant

GRP-070. A member removal, invitation or admin change the user confirmed is sent once, for the account that confirmed it, across an account switch, a failed switch, a new identity and another account's sign-out or wipe. Its own account's sign-out or wipe and a replaced runtime drop it for good. After a switch, a failure notice names the group and the account, and another account never sees the waiting change; if MDK asks for consent after the switch, no prompt appears and no consent is passed on. If MDK's "Group still syncing" prompt is already open at the switch, it closes. In that case, or if the user taps Continue and switches before the app finishes checking the roster again, consent is not passed on, the change is not made, and the same notice appears. Add to groups shows no notice; its strip marks the group as waiting after switching back. `ProfileGroupChangeAccountEventsTest` checks the same for Add to groups and Make admin on a profile.

## Owning primitive or boundary

`state/MemberChangeLifetimes.kt`, `state/GroupRosterChangeQueue.kt`, `state/ProfileGroupInvites.kt`, `state/AppStateProfileGroups.kt`, `state/AppStateProfilePromotion.kt` and `forgetAccountRuntimeMirrors` in `state/PendingExternalTreeInvites.kt`
