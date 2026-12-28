# AppLockPersistenceThreadingCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AppLockPersistenceThreadingCoverageTest.kt)

## Invariant

Unlock and background timestamp writes share one Main-ordered, off-main writer; both wall and boot-relative clocks are captured at the event, unlock publishes immediately while background grace validates credentials off-main before publishing or persisting, every lock decision checks the boot-relative baseline and expires immediately when `BOOT_COUNT` changes or cannot be verified, the existing background eligibility gate remains, disabled App Lock skips lifecycle credential probes, every controller credential probe runs inside `withContext(persistenceDispatcher)`, and transient/unreadable biometric or keyguard statuses fail closed without clearing an active lock.

## Owning primitive or boundary

`state/AppState.kt` app-lock timestamp callbacks, `state/AppLockController.kt`, `state/AppLockSettings.kt`, `state/AppLockPreferences.kt`
