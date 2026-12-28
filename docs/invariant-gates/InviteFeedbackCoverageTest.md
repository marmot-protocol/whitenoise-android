# InviteFeedbackCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/InviteFeedbackCoverageTest.kt)

## Invariant

No production path reports an invitation with a fixed "sent" result. That add-member and add-to-groups results carry MDK's acceptance, and a lost reply stays not confirmed, is exercised by `AtomicAdminInviteTest`, `ProfileGroupInviteWaitTest` and `ProfileAddableGroupsTest`.

## Owning primitive or boundary

`presentInviteAccepted` in `state/ConversationControllerAdministration.kt` and its callers, `inviteProfileToGroup(s)` in `state/AppStateProfileGroups.kt`, `profileGroupInviteToast` in `state/AppStatePresentation.kt`
