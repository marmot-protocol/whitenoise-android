# ConversationSendRecompositionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationSendRecompositionTest.kt)

## Invariant

A send or a same-kind chat-list row update recomposes only the rows that changed. When every visible row host re-runs, the callbacks it rebuilds compare equal to the ones each bubble holds, so no unchanged bubble recomposes.

## Owning primitive or boundary

`ui/conversation/ConversationTimelineItem.kt`, `TimelineRow.kt` and `messages/MessageBubble.kt`
