# ProfileSheetContactEditorCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/profile/ProfileSheetContactEditorCoverageTest.kt)

## Invariant

The user profile's Contact settings link keeps its nickname-discovery subtitle wired, the Contact settings private-details row adapts its title and value to saved nickname and notes (showing the add prompt when empty, the saved nickname when set, or `Notes saved` when only notes exist), and the private editor labels its input `Nickname`.

## Owning primitive or boundary

`personProfilePrivateDetailsRowLabels`, `PersonProfilePrimaryGroup`, `PersonProfileContactSettingsScreen` in `ui/profile/PersonProfileSections.kt` and `ProfileSheet.kt`
