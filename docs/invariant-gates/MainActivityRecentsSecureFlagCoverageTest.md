# MainActivityRecentsSecureFlagCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/MainActivityRecentsSecureFlagCoverageTest.kt)

## Invariant

Recents privacy applies before the first frame and on every foreground return, owning only its own secure-flag reference. With App Lock on, API 33+ disables the Recents snapshot from composition, before the first frame and on every setting change, without holding `FLAG_SECURE` (`RecentsScreenshotPolicyTest` covers the API gate).

## Owning primitive or boundary

`MainActivity.kt` secure-flag handling, `AppLockBackgroundSecureFlag.kt` `AppLockRecentsProtection`
