# ScopedSettingsRecoveryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ScopedSettingsRecoveryTest.kt)

## Invariant

A new scoped choice survives an unrelated failed import. A device clear can proceed while an account refresh starts. An account clear does not need to import legacy chat values. A chat clear uses the accepted owner list and preserves a newly loaded profile’s shared legacy value.

## Owning primitive or boundary

`state/AppScopedSettings.kt` and `state/ScopedSettingsMigration.kt`
