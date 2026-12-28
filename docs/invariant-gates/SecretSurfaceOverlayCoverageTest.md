# SecretSurfaceOverlayCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/SecretSurfaceOverlayCoverageTest.kt)

## Invariant

`AccountKeysScreen`, `AccountKeysDialogs`, and `SignInScreen` enforce `ProtectDialogInput` overlay/obscured-touch guards and `SecureFlagPolicy.SecureOn` on their secret dialogs (#5395).

## Owning primitive or boundary

`ui/common/DialogInputProtection.kt`, `ui/settings/AccountKeysScreen.kt`, `ui/settings/AccountKeysDialogs.kt`, `ui/onboarding/SignInScreen.kt`
