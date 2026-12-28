# ProfileEditTextRestorationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/profile/ProfileEditTextRestorationTest.kt)

## Invariant

Changing the shell's ancestor key keeps the Settings route's saveable key stable. The same account keeps typed text, a removed picture and edit mode after its live owner changes. A different account starts from its own profile in read mode.

## Owning primitive or boundary

`ui/navigation/ShellNavDisplay.kt`, `ui/profile/ProfileEditFields.kt` savers and `ui/profile/ProfileEditScreen.kt`
