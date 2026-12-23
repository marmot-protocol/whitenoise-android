# MainActivityAppUnlockLifecycleCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/MainActivityAppUnlockLifecycleCoverageTest.kt)

## Invariant

App-lock authentication requires keystore-backed crypto, binds every terminal callback to the current session, survives activity recreation without relaunching, gates App Lock disabling/weakening behind device-credential challenges, enforces `FLAG_SECURE` on Compose `Dialog` windows, defers all deep links behind App Lock, and interrupts active voice capture when App Lock engages.

## Owning primitive or boundary

`MainActivity.kt` authenticated session, `DevicePrivacyScreen.kt`, `WindowSecureFlag.kt`, `InboundLinkEffect.kt`, `AppLockController.kt`
