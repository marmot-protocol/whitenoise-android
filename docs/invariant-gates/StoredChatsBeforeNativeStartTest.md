# StoredChatsBeforeNativeStartTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/StoredChatsBeforeNativeStartTest.kt)

## Invariant

Startup opens the remembered account's stored chats while MarmotKit starts only when that account is signed in with setup finished and every account's signer is known before start (a key on the device or Amber recorded on this device). If any account uses a remote signer (NIP-46) or an external signer the app has no record of, startup waits until MarmotKit's start call returns. A signed-out account is never shown early, and neither is an account still being set up or one whose recorded wipe has not finished. If start fails, the app closes the failed runtime first, and then the startup error with Retry replaces the chats. Retry then starts MarmotKit again, including after a wipe during the failed start or a failure in a later startup step. If start signs out or removes the account already shown, startup leaves that account and clears its data from memory. Startup does this before it waits for the notification receiver or a signer app. If another account's unfinished setup is open when start signs out or removes the shown account, or opens while startup leaves that account, the setup stays open. Startup opens no other account over it, does not report an error, and clears the left account's data from memory. If start or a later startup step fails, the app closes an open setup so the startup error with Retry shows, the error hides the sign-up form too, and the typed form does not come back after Retry. If start or a later step fails while another account's setup or chats are still being read, the app drops that account choice so neither opens over the startup error even if the read finishes, and the person can choose the account again after Retry.

## Owning primitive or boundary

`state/NativeStart.kt`, `state/StartupCoordinator.kt`, `state/AppState.kt` bootstrap, `state/AppStateExternalSigners.kt`, `state/AmberSignersBesideNativeStart.kt`, `state/AppProfileSignUp.kt`, `ui/onboarding/setup/AccountSetupCoordinator.kt`
