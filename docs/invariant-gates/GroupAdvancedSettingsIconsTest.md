# GroupAdvancedSettingsIconsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/group/GroupAdvancedSettingsIconsTest.kt)

## Invariant

Chat settings and Chat defaults use one leading icon to identify each preference. Inherited values announce their source, and customizing a setting keeps its leading icon.

## Owning primitive or boundary

`ui/settings/ScopedSettingKit.kt`, `ui/group/GroupDetailsOverviewActions.kt` and `translation/ScopedTranslationSettingsPage.kt`
