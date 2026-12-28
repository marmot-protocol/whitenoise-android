# AccountKeysExportDeliveryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/AccountKeysExportDeliveryTest.kt)

## Invariant

Key export requires current authentication and account ownership. Document results arriving while stopped or under App Lock wait for the original account and deadline. A save interrupted before its provider opens discards the empty document and reports the failure only to the original account.

## Owning primitive or boundary

`ui/settings/RawKeyExportAuthentication.kt`, `ui/settings/KeyFileExport.kt`
