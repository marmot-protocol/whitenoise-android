# AccountWipeSafetyTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/AccountWipeSafetyTest.kt)

## Invariant

Sign out & wipe on the Profile keys screen runs in this order: backup step, sheet, typed keyword, device credential, wipe. An account whose key is stored on this device with no saved copy recorded, whether its stage is pending, put off with Not now, a clipboard copy, an older version's saved stage that may be one, or missing, gets the backup step before the sheet, and the sheet then says no saved copy is recorded instead of promising a second sign-in. Save key leaves the wipe for the export and wipes nothing. With App Lock on, the typed keyword starts nothing until a fresh device credential is accepted, for local and external signer accounts alike, and a check that cannot be shown wipes nothing. App Lock without a screen lock is off in effect, so neither wipe asks then, the same rule as Erase all app data. A confirmed wipe starts nothing while another wipe or a sign-out runs.

## Owning primitive or boundary

`ui/settings/AccountWipeAndSignOut.kt` `AccountWipeFlow`, `ui/settings/AccountWipeCredential.kt` `rememberAccountWipeStart` and `startAccountWipeAfterCredential`, `ui/settings/AccountWipeKeyBackup.kt` `AccountWipeExplanation`, `state/PrivateKeyReminders.kt` `noSavedCopyRecorded`, `ui/settings/EraseAllAppData.kt` `requestAfterDeviceCredential`
