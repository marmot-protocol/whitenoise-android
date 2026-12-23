# GlobalSearchResultsScreenshotTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/GlobalSearchResultsScreenshotTest.kt)

## Invariant

An admitted Global Search result shows its hydrated mention label and bold match. At 320dp, 200% font scale and RTL, an ellipsized wide label leaves the matched word visible on the second line.

## Owning primitive or boundary

`ui/chats/GlobalSearchResultSnippet.kt`, `ui/chats/GlobalSearchResultRow.kt`
