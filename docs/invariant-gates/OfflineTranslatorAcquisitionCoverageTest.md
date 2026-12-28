# OfflineTranslatorAcquisitionCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/translation/OfflineTranslatorAcquisitionCoverageTest.kt)

## Invariant

Every translator install or recovery entry point uses one shared route, Zapstore is preferred only for a reviewed APK that fits the device and passes the signer and minimum version checks, and the fallback is a verified publisher release.

## Owning primitive or boundary

`translation/OfflineTranslatorAcquisition.kt` route and `OfflineTranslatorEngineAction`
