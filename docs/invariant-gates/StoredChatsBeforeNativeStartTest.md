# StoredChatsBeforeNativeStartTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/StoredChatsBeforeNativeStartTest.kt)

## Invariant

Startup opens the remembered account's stored chats while MarmotKit starts only when that account is signed in with setup finished and every account's signer is known before start (a key on the device or Amber recorded on this device). If any account uses a remote signer (NIP-46) or an external signer the app has no record of, startup waits until MarmotKit's start call returns. A signed-out account is never shown early, and neither is an account still being set up or one whose recorded wipe has not finished. If start fails, the startup error with Retry replaces the chats at once and the runtime is closed. Retry then starts MarmotKit again, including after a wipe during the failed start or a failure in a later startup step. If start signs out the account already shown, startup clears that account's data from memory.

## Owning primitive or boundary

`state/NativeStart.kt`, `state/StartupCoordinator.kt`, `state/AppState.kt` bootstrap, `state/AppStateExternalSigners.kt`, `state/AmberSignersBesideNativeStart.kt`
