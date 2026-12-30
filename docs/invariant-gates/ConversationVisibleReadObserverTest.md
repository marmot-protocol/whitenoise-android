# ConversationVisibleReadObserverTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ConversationVisibleReadObserverTest.kt)

## Invariant

The production visible-read observer deduplicates settled anchors and admits the newest visible read while earlier writes and window anchors are still settling. After Back, the chat-list overlay clears the unread count and the mention marker when that read covers the tail (#5897). Foreground and ownership bounces and manual unread reminders that arrive while an earlier read is in flight still retry once visibility returns.

## Owning primitive or boundary

`observeConversationVisibleReads` in `ui/conversation/ConversationVisibleReads.kt` and `enqueueVisibleReadUpTo` in `state/ConversationControllerReadState.kt`
