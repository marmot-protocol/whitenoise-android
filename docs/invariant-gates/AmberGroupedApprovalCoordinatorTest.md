# AmberGroupedApprovalCoordinatorTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/amber/AmberGroupedApprovalCoordinatorTest.kt)

## Invariant

Direct grouped Amber launches re-verify the saved signer package and pinned signing certificate immediately before launching the Activity, refusing to launch when the certificate changes or the binding was cleared while still allowing interactive `get_public_key` login.

## Owning primitive or boundary

`amber/AmberActivityCoordinator.kt` `attemptGroupedLaunch`, `amber/Nip55SignerProtocol.kt` `canLaunchExplicitSigner`
