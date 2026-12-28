# Nip55SignerCertificateTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/amber/Nip55SignerCertificateTest.kt)

## Invariant

The saved external signer carries the SHA-256 of its signing certificate. Every request is refused, and the saved signer cleared so the user links again, when the installed package is signed by a different certificate or its certificate cannot be read. A signer saved before pinning is pinned on its next successful use, and a rotated signer whose lineage contains the pinned certificate keeps working.

## Owning primitive or boundary

`amber/Nip55SignerProtocol.kt` `saveSignerPackage` and `verifySignerCertificate`, `amber/Nip55SignerPure.kt` `decideSignerCertificate`, `amber/AmberExternalSigner.kt` `request`
