# ProfileEditSaveButtonTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/profile/ProfileEditSaveButtonTest.kt)

## Invariant

Settings Profile saving skips lookup for an unchanged Lightning address, keeps a held save readable with submitted values and a Saving status, restores the confirmed profile and retains the draft for retry on failure, and prevents a stale completion from changing another account's draft or feedback.

## Owning primitive or boundary

`ui/profile/ProfileEditScreen.kt` and `state/AppProfileSave.kt`
