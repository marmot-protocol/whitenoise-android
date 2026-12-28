# PrivateKeyExportAuthenticationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/PrivateKeyExportAuthenticationTest.kt)

## Invariant

Encrypted private-key export requires a current device-authentication result, the same dialog consent and a valid passphrase before native encryption, picker or preview; dismissal, reopening or stop rejects a late result.

## Owning primitive or boundary

`gateExport` in `ui/settings/RawKeyExportAuthentication.kt`
