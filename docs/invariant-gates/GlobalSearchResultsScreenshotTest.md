# GlobalSearchResultsScreenshotTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/GlobalSearchResultsScreenshotTest.kt)

## Invariant

An admitted Global Search result shows its hydrated mention label and bold match. At 320dp, 200% font scale and RTL, an ellipsized wide label leaves the matched word visible on the second line. A short bold match is never cut through at any row width from 100 to 260dp, at 100% and 200% font scale. A match that fits one line but leaves no room for an ellipsis shows whole without the text after it, and a match that needs two lines keeps the two-line paragraph. Neither line is sliced inside a character, so a combining accent or a joined emoji at either end of the match stays whole. The same holds for a message without a mention. A short match at the end of a long message is never hidden or cut at any row width from 100 to 260dp, at both 100% and 200% font scale. TalkBack gets the whole preview exactly once as one text, with member names and custom emoji by name. This also holds when the match has its own line or the text after it is not drawn, and `GlobalSearchResultRowTest` checks this.

## Owning primitive or boundary

`ui/chats/GlobalSearchResultSnippet.kt`, `ui/chats/GlobalSearchResultRow.kt`
