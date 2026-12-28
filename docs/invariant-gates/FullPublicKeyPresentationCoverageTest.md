# FullPublicKeyPresentationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/FullPublicKeyPresentationCoverageTest.kt)

## Invariant

Every full-screen identity view shows the whole public key in five-character groups, and the grouping stays display only, never reaching a copy, share or QR code.

## Owning primitive or boundary

`FullPublicKey` in `ui/settings/FullPublicKey.kt`, used by Person Profile, Share & Connect, Profile QR and Account & Keys
