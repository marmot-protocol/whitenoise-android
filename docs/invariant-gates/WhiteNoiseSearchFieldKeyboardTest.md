# WhiteNoiseSearchFieldKeyboardTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/WhiteNoiseSearchFieldKeyboardTest.kt)

## Invariant

The Search key hides the keyboard in every shared search field, and the text stays. A field that passes its own keyboard action runs only that action.

The one exception is the emoji search in the message composer. Hiding the keyboard there closes the search and clears the query, so its Search key does nothing. `EmojiPickerRecentsBehaviorTest.composerSearchKeyKeepsQueryAndMatches` covers it.

## Owning primitive or boundary

`WhiteNoiseCompactSearchField` in `ui/common/WhiteNoiseSearchField.kt`, both the text-value and the `TextFieldState` version
