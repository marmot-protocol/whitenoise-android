# KeyActionUnlockCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/KeyActionUnlockCoverageTest.kt)

## Invariant

Every unlock for a protected settings action (private key reveal, copy and export, History backups, Erase all app data and weakening App Lock) that does not go through names its reason and runs nothing: a missing screen lock, a Keystore failure, cancel, lockout, timeout, an unavailable sensor, a failed key check and a stop that finds the prompt still open each report their own message, a late success after a stop runs nothing, and a cancel the app makes itself reports nothing. A failure while an export dialog is open is told in that dialog's polite live region, and as the app's notice otherwise. A reason the dialog shows when the screen stops moves to the app's notice as the dialog closes, and asking again clears the dialog's last reason so a repeated one is announced again (#6219).

## Owning primitive or boundary

`ui/settings/RawKeyExportAuthentication.kt`, `ui/settings/HistoryBackupsActionAuth.kt` and `ui/settings/AccountKeysDialogs.kt`
