# Nip55PerAccountAndIpcHardeningCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/amber/Nip55PerAccountAndIpcHardeningCoverageTest.kt)

## Invariant

NIP-55 signer package and certificate bindings are isolated per normalized account pubkey, never saved inside `AmberSignerController.parsePublicKey` before validation and commit, and never overwritten by another account, aborted login, or unauthenticated setup-reconnect `get_public_key` reply; interactive Amber prompts are gated on started, unlocked foreground state (`MainActivityAmberLauncher.kt`, `AmberActivityCoordinator.kt`). External signer and dictation result Intents pass `readableInboundIntent`, and `AmberSignerRelay` copies only allowlisted NIP-55 primitive and string extras rather than bulk `putExtras` (#5052, #5126).

## Owning primitive or boundary

`MainActivity.kt`, `MainActivityAmberLauncher.kt`, `amber/Nip55SignerBindings.kt`, `amber/AmberSignerController.kt`, `amber/AmberExternalSigner.kt`, `amber/AmberSignerChoiceReceiver.kt`, `amber/AmberSignerRelay.kt`, `amber/AmberSignerRelayActivity.kt`, `amber/AmberActivityCoordinator.kt`, `state/AppStateExternalSigners.kt`, `ui/onboarding/setup/AccountSetupClient.kt`, `audio/ConversationDictationActivityResult.kt`, `ui/WhiteNoiseApp.kt`
