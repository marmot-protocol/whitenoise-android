# GroupRosterAccountEventsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/GroupRosterAccountEventsTest.kt)

## Invariant

GRP-070. A confirmed member removal, invitation or admin change is sent once, for the account that confirmed it, across an account switch, a failed switch, a new identity and another account's sign-out or wipe. Only a completed sign-out, wipe or device unlink of its own account, or a replaced runtime, drops it for good. A failed sign-out or wipe only delays it, and a new runtime generation from another account's wipe only restarts it. A second removal or admin change for a member whose change is waiting is refused. Another account never sees a waiting change. After a switch, one notice names the group and account when a change fails, including an invitation that MDK accepts and fails at once. If the chat was only closed, with no account switch, the same named notice appears for every failed change. If the same chat is open again when the change fails, the ordinary notice without group or account appears. While that account's sign-out or wipe is running, a failure notice waits and never shows if that completes. If MDK confirms a change while its account's sign-out or wipe is running and that sign-out or wipe then fails, no failure notice appears because the change was made. Queued roster changes catch up for their original owner across switches. If consent is needed, no question is shown to another account. A switch before acknowledgement invalidates every earlier answer. Only a fresh answer can approve the retry. Profile promotions still report an interrupted question. For Add to groups, if that prompt closes because of the switch, there is no notice at first and the strip marks the group as waiting after switching back. Only one strip exists, so if the other account starts its own Add to groups first, the notice names the group instead. `ProfileGroupChangeAccountEventsTest` checks the same for Add to groups and Make admin on a profile.

Choosing Wait never causes a notice, even when a switch or wipe starts before Android processes the choice. If a sign-out or wipe that closed the prompt fails, the prompt opens again when the account is back in view.

## Owning primitive or boundary

`state/MemberChangeLifetimes.kt`, `state/GroupRosterChangeQueue.kt`, `state/ProfileGroupInvites.kt`, `state/AppStateProfileGroups.kt`, `state/AppStateProfilePromotion.kt` and `forgetAccountRuntimeMirrors` in `state/PendingExternalTreeInvites.kt`
