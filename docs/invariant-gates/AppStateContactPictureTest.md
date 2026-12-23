# AppStateContactPictureTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AppStateContactPictureTest.kt)

## Invariant

Each account can save private details for another profile on the same device. The owner sees its nickname, notes and picture, self lookups keep public identity, and obsolete editors cannot save after an account switch.

## Owning primitive or boundary

`state/AppContactDetails.kt`, `state/ProfilePresentationNames.kt`
