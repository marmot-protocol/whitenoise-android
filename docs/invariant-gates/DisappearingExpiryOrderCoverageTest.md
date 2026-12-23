# DisappearingExpiryOrderCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/DisappearingExpiryOrderCoverageTest.kt)

## Invariant

Disappearing-message expiry deferral, foreground sweep rows, retained expiry checks, and read anchoring derive row order only from `loadedTimelineMessagesInDisplayOrder()`, which deduplicates optimistic-first by raw message id before display ordering and never reads append-only `timelineOrder` positions, while `insertTimelineItemId` keeps its O(1) append. Send-time deferral reads only the read cursor and timestamp fixed when the visit opened, never the optimistic `lastReadMessageId`, so only read anchors written after a successful `markTimelineMessageRead` end it.

## Owning primitive or boundary

`state/ConversationControllerExpirySweep.kt`, `ConversationControllerProjection.kt`, `ConversationControllerReadState.kt` and `ConversationController.kt`
