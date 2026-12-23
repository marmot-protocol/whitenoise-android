# EmojiSheetFieldAnchorCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/EmojiSheetFieldAnchorCoverageTest.kt)

## Invariant

An emoji sheet opened from a text field opens underneath the field at the height left below it and never covers it; only reviewed reaction pickers with no text field keep the tall unanchored sheet.

## Owning primitive or boundary

`ui/common/EmojiSheetFieldAnchor.kt` and the `fieldAnchor` of `EmojiPickerSheet`
