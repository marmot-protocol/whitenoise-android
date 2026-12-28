# NativeAttachmentPermissionsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/NativeAttachmentPermissionsTest.kt)

## Invariant

Network callback equivalence retains the current automatic-transfer approval only for the same runtime, accounts and evaluated inputs; changed inputs, failed applies and A→B→A changes require a fresh evaluation.

## Owning primitive or boundary

`state/NativeAttachmentPermissions.kt`, `state/ValidatedInternetNetworkTracker.kt` and `state/AppState.kt`
