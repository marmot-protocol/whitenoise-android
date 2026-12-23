# ConversationJumpToNewestPagingCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationJumpToNewestPagingCoverageTest.kt)

## Invariant

A Jump to newest tap reaches the newest edge when a history page is already in flight: a page that is still running is waited out, not read as one that finished without new rows, and the window it leaves is asked to return to the latest again. A page that ran and made no progress still ends the tap, so the control stays usable for a retry, and once a reader takes over the walk moves the window no further, not even a return already waiting for the window guard.

## Owning primitive or boundary

`loadToNewestEdge` in `ui/conversation/ConversationLatestWindowReturn.kt`, `loadConversationTimelineToNewest` in `ui/conversation/ConversationLogic.kt`, `awaitPageInFlight` in `state/ConversationTimelinePaging.kt` and `returnToLatestWindow` in `state/ConversationWindow.kt`
