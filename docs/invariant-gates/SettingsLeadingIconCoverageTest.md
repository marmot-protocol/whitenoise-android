# SettingsLeadingIconCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/SettingsLeadingIconCoverageTest.kt)

## Invariant

Every switch, link and action row on each settings subpage draws a decorative leading glyph through `SettingsLeadingIcon`, with no glyph repeated within a group.

## Owning primitive or boundary

`ui/settings/SettingsComponents.kt` `SettingsLeadingIcon`
