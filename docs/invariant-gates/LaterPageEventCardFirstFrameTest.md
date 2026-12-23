# LaterPageEventCardFirstFrameTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/LaterPageEventCardFirstFrameTest.kt)

## Invariant

Through the real conversation controller, Markdown parse and card resolver, an older page, a visible-row report (including a chat of only the reader's own messages) or a live window is applied only after the cached cards of its new rows are read, so a 400 ms cold read still composes the card Loaded on its first frame and the page joins the visible rows in one frame. An automatic older page sends its anchor and page commands in order while a refresh of the unchanged visible anchor is held, and the final page reads that card once. If the anchor changed to include a card, its first frame is still Loaded. A plain live window behind a warming window shows after it, in order. The read parses, reads and fills its snapshot with the main thread held, needing only its final resume. A read beyond the bounded card budget still applies the page at the budget, and a page without cards is applied at once without a read.

## Owning primitive or boundary

`warmLaterPageEventCards` in `state/ConversationEventCardPresentation.kt` and `pageOlderIfActive` in `state/ConversationTimelinePaging.kt`
