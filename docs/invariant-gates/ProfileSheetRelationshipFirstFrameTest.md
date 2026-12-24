# ProfileSheetRelationshipFirstFrameTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/profile/ProfileSheetRelationshipFirstFrameTest.kt)

## Invariant

The profile's Follow and Block rows open on the state the app already holds. Follow shows the latest tapped choice while a write is out, also after the profile is reopened, sends one write at a time, and returns to the confirmed state with a notice when that choice fails. A choice still waiting when its account has signed out is not sent. An unknown Follow row becomes usable once the follow read returns; a failed read keeps the state already shown.

## Owning primitive or boundary

`AppProfileFollows` and `rememberProfileFollowAction` in `ui/profile/ProfileRelationshipSeeds.kt`
