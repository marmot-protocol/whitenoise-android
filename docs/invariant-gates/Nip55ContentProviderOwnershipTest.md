# Nip55ContentProviderOwnershipTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/amber/Nip55ContentProviderOwnershipTest.kt)

## Invariant

NIP-55 ContentResolver queries verify via PackageManager that the authority resolves to an enabled, exported ContentProvider declared by the pinned signer package before issuing any query.

## Owning primitive or boundary

`amber/Nip55SignerProtocol.kt` `queryViaContentResolver` and `ownedContentAuthority`
