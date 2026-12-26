# StoredChatsBeforeNativeStartTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/StoredChatsBeforeNativeStartTest.kt)

## Invariant

Stored chats open during native start only when the remembered account is signed in with setup complete, no unfinished recorded wipe exists, and every linked account uses device-held signing keys with no external signing. Any linked external signer, even on a secondary account, holds startup until native start finishes. MDK restores NIP-46 sessions during native start. Android adopts restored sessions or registers Amber afterward. A signed-out account is never shown early, and neither is an account still being set up or one whose recorded wipe has not finished. If start fails, the app closes the failed runtime first, and then the startup error with Retry replaces the chats. Retry then starts MarmotKit again, including after a wipe during the failed start or a failure in a later startup step. If start signs out or removes the account already shown, startup leaves that account and clears its data from memory. Startup does this before it waits for the notification receiver. If another account's unfinished setup is open when start signs out or removes the shown account, or opens while startup leaves that account, the setup stays open. Startup opens no other account over it, does not report an error, and clears the left account's data from memory. If start or a later startup step fails, the app closes an open setup so the startup error with Retry shows, the error hides the sign-up form too, and the typed form does not come back after Retry. If start or a later step fails while another account's setup or chats are still being read, the app drops that account choice so neither opens over the startup error even if the read finishes, and the person can choose the account again after Retry.

## Owning primitive or boundary

`state/NativeStart.kt`, `state/StartupCoordinator.kt`, `state/AppState.kt` bootstrap, `state/AppStateExternalSigners.kt`, `state/AppProfileSignUp.kt`, `ui/onboarding/setup/AccountSetupCoordinator.kt`
