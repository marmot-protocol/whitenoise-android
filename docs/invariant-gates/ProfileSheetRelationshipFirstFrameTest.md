# ProfileSheetRelationshipFirstFrameTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/profile/ProfileSheetRelationshipFirstFrameTest.kt)

## Invariant

The profile's Follow and Block rows open on the state the app already holds. Follow shows the latest tapped choice while a write is out, also after the profile is reopened, sends one write at a time, and returns to the confirmed state with a notice when that choice fails. A choice whose turn comes while its account is signed out is not sent, and neither is one whose account has been wiped or removed, even if it is signed in again. Signing out and back in before that turn keeps it, and another account's sign-out or wipe only delays it. An unknown Follow row becomes usable once the follow read returns; a failed read keeps the state already shown.

## Owning primitive or boundary

`AppProfileFollows` and `rememberProfileFollowAction` in `ui/profile/ProfileRelationshipSeeds.kt`
