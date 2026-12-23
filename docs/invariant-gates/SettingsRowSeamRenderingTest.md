# SettingsRowSeamRenderingTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/SettingsRowSeamRenderingTest.kt)

## Invariant

Connected AMOLED settings groups keep one white perimeter and uniform dimmer seams whatever each row's enabled or busy state; disabled rows grey only their content.

## Owning primitive or boundary

`ui/settings/SettingsRowDefaults.kt` `settingsRowBorder`
