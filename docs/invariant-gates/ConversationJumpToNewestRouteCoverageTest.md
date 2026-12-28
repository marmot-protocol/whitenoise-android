# ConversationJumpToNewestRouteCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationJumpToNewestRouteCoverageTest.kt)

## Invariant

Driven frame by frame through the production conversation route, Jump to newest never appears while the reader stays at the newest message: not for a one-line or multi-line send, two quick sends, the engine confirming a send, or a short incoming message. A window MDK opened parked at the first unread message returns to the latest once the reader sees the newest message, so later rows are not held back. A following window parks at a visible row once the reader settles in history, and a new message arriving at the newest edge never parks it. With unread arrivals in a measured parked window, the arrow reaches the physical tail on the next frame while older paging is blocked. The window then returns to live mode and follows the next arrival. With two loaded unread mentions, the @ control shows the older one on the next frame.

## Owning primitive or boundary

`conversationJumpToNewestVisible`, wired in `ui/conversation/ConversationScreen.kt`; `newestEdgeRequest` in `ui/conversation/ConversationLatestWindowReturn.kt`, run by `collectNewerPagingRequests`
