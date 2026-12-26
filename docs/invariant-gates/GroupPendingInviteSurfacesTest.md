# GroupPendingInviteSurfacesTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/group/GroupPendingInviteSurfacesTest.kt)

## Invariant

Group management shows the pending members the Members page shows, with the same rows. A large invite composes only the rows near the screen. A pending person's profile says so in one line without a tap action, and does not repeat their picture, name or key. Both end with the invitation. Someone already on the roster never shows as pending.

## Owning primitive or boundary

`ui/group/GroupDetailsMembersPage.kt` `rememberGroupPendingInvites`, `ui/group/GroupManagementPendingInvites.kt` `groupManagementPendingInvites`, `ui/group/GroupInviteDeliveryUi.kt` `GroupPendingInviteRow` and `ui/profile/ProfileSheetPendingInvite.kt` `ProfileSheetPendingInvite`
