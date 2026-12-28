# AvatarPreparationRecoveryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/AvatarPreparationRecoveryTest.kt)

## Invariant

Interrupted avatar preparation offers same-origin recovery guidance once. Uploaded profile drafts are preserved for explicit Save, and retired-owner results are rejected.

## Owning primitive or boundary

`ui/common/AvatarPreparationRecovery.kt` and profile/group image request owners
