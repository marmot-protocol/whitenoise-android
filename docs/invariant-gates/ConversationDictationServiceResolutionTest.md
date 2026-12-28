# ConversationDictationServiceResolutionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationServiceResolutionTest.kt)

## Invariant

Dictation discovery excludes unverified packages occupying `app.offlinespeechtotext`, saved third-party selections pin their signing certificate once on upgrade (TOFU) without silently switching providers, and any later signer mismatch fails closed and clears the saved preference.

## Owning primitive or boundary

`audio/ConversationDictationProviders.kt` `attachDiscoveredProviderMetadata`, `state/DictationProviderDiscovery.kt` `reconcileSavedDictationProvider`, `audio/AndroidConversationDictationPlatform.kt` `prepareProviderSelection`
