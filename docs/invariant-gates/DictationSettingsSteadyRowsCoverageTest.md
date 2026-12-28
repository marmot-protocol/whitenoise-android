# DictationSettingsSteadyRowsCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/DictationSettingsSteadyRowsCoverageTest.kt)

## Invariant

Dictation settings shows the missing-app recommendation as soon as the package check ends, without waiting for speech provider discovery. A later visit starts from the last result, and rows stay in place while the checks run again. The privacy text is neither shown nor announced until the current provider is known.

## Owning primitive or boundary

`ui/settings/DictationSettingsScreen.kt`
