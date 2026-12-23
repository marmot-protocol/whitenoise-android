# SettingsPageMorphCaptureTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/SettingsPageMorphCaptureTest.kt)

## Invariant

A full-page host records its settled frame into a Picture, and reads the viewport inputs that invalidate it, only in a theme whose leaving contour transition can replay it, so the borderless light and dark themes never record, while an AMOLED route entered without motion still records for its next leave.

## Owning primitive or boundary

`ui/settings/SettingsCardMorph.kt` `rememberSettingsCardMorphHost`, `ui/settings/SettingsPageMorph.kt` `draw`
