# ConversationDictationScopedDisclosureTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationScopedDisclosureTest.kt)

## Invariant

Non-verified dictation disclosure consent is scoped to `(packageName, signerSha256)`, never carries over to another package or a re-signed replacement, ignores the retired install-wide boolean, and fails closed when package or signer identity is missing.

## Owning primitive or boundary

`audio/ConversationDictationDisclosure.kt`, `audio/ConversationDictationControllerStartGate.kt` `pendingDisclosureForCurrentProvider`
