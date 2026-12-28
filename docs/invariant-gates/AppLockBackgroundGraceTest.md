# AppLockBackgroundGraceTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AppLockBackgroundGraceTest.kt)

## Invariant

Background App Lock grace captures lifecycle-edge clocks and grants or persists grace only after off-main probe validation: `ConfirmedUnavailable` expires prior baselines so credential recovery requires a fresh unlock, `Indeterminate` fails closed without granting grace or persisting a baseline, foreground returns racing validation stay covered until validated, and wall-clock rollback during deferred evaluation expires grace.

## Owning primitive or boundary

`state/AppLockController.kt`
