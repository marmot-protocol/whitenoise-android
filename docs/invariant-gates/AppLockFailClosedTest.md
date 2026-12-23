# AppLockFailClosedTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AppLockFailClosedTest.kt)

## Invariant

App Lock and device-link credential probes fail closed on transient, unsupported, unknown or unreadable biometric/keyguard statuses while honoring active device PINs and clearing locks only on confirmed non-secure absence; foreground recovery covers synchronously before off-main probing, `Indeterminate` recovery re-engages the lock, unified probe ownership rejects stale results across overlapping refresh/foreground/enable flows, and repeated `updateRequired(true)` stays idempotent.

## Owning primitive or boundary

`state/AppLockSettings.kt`, `state/AppLockController.kt`, `state/AppLockControllerProbes.kt`, `ui/devices/DeviceLinkAuthGate.kt`
