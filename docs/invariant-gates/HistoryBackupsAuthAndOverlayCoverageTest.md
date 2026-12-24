# HistoryBackupsAuthAndOverlayCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/HistoryBackupsAuthAndOverlayCoverageTest.kt)

## Invariant

History backups setup, phrase reveal/rotation, and turn-off require CryptoObject-bound `rememberDeviceCredentialChallenge` authentication that interrupts a pending challenge on stop (reporting why) and cancels it on disposal and ownership loss, and `AccountKeysScreen`, `AccountKeysDialogs`, `HistoryBackupsScreen`, and `SignInScreen` enforce `ProtectDialogInput` overlay/obscured-touch guards and `SecureFlagPolicy.SecureOn` on their secret dialogs.

## Owning primitive or boundary

`ui/settings/HistoryBackupsActionAuth.kt`, `ui/common/DialogInputProtection.kt`, `ui/settings/HistoryBackupsScreen.kt`, `ui/settings/AccountKeysScreen.kt`, `ui/settings/AccountKeysDialogs.kt`, `ui/onboarding/SignInScreen.kt`
