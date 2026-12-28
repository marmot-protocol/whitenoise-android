# Nip55SignerParsingTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/amber/Nip55SignerParsingTest.kt)

## Invariant

The default pre-approved Amber NIP-55 login grant set (`Nip55.LOGIN_PERMISSIONS`) lists each pre-approved grant once (including both kind 450 and kind 490 v3 identity proofs, MLS kinds, kind 13 seal, relay lists, and NIP-44 encrypt/decrypt, while keeping optional profile kind 0 out of the pre-approved login set), serializes to the canonical `permissions` JSON payload, rejects invalid operation/kind pairs, and preserves NIP-55 ContentResolver, activity-result, aggregate-result, intent-budget, and version-gating wire parsing contracts.

## Owning primitive or boundary

`amber/Nip55SignerProtocol.kt` `LOGIN_PERMISSIONS` and `loginPermissionsJson`, `amber/Nip55SignerPure.kt`, `amber/AmberAggregateResults.kt`
