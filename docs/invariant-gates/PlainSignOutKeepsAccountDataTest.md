# PlainSignOutKeepsAccountDataTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/PlainSignOutKeepsAccountDataTest.kt)

## Invariant

Plain sign-out, through the real `signOutActiveAccount`, keeps the account's private contact nicknames, notes and pictures, its chat folders and its key-backup stage on this device for signing back in, as the sign-out sheet promises. Only Sign out & wipe and Erase all app data delete them.

## Owning primitive or boundary

`state/AppState.kt` `finishOwnedSignOutLocked` and `clearSignedOutAccountMemory`, `state/AccountResidueCleanup.kt` `resetContactDisplayAfterSignOut`, `state/SignUpProfileDelivery.kt` `forgetAccountLeftovers` and `forgetWipedAccountLeftovers`
