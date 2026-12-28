# TranslationEngineLaunchTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/translation/TranslationEngineLaunchTest.kt)

## Invariant

Offline Translator detection and direct launch require a single-signer installation verified against the pinned publisher certificate, routing unverified, unsigned, or multi-signer packages to the public acquisition fallback without launching them.

## Owning primitive or boundary

`translation/TranslationEngineDiscovery.kt` `hasVerifiedOfflineTranslatorPackage`, `translation/OfflineTranslatorAcquisition.kt` `offlineTranslatorInstalled` and `openOfflineTranslator`
