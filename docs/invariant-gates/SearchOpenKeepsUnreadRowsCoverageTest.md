# SearchOpenKeepsUnreadRowsCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/SearchOpenKeepsUnreadRowsCoverageTest.kt)

## Invariant

When a chat opens from a global search result, the read anchor does not move while the first landing keeps the transcript hidden or before the list lays out newly loaded messages. Once the transcript appears and that layout finishes, the read anchor starts from the rows shown on screen, including those at the first unread message when the landing fails. Leaving the chat before the transcript appears marks nothing read.

## Owning primitive or boundary

`ConversationReadAnchorEffect` in `ui/conversation/ConversationUnreadTracking.kt` and `restingRowsAreReadable` in `ui/conversation/ConversationTranscriptReveal.kt`.
