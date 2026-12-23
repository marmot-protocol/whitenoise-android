# ConversationVisibleReadObserverTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ConversationVisibleReadObserverTest.kt)

## Invariant

The production visible-read observer deduplicates settled anchors while decoupling snapshot observation from slow read, dismissal and anchor IO, so foreground/ownership bounces and manual unread reminders arriving while an earlier read is still in flight still retry once visibility returns.

## Owning primitive or boundary

`observeConversationVisibleReads` in `ui/conversation/ConversationVisibleReads.kt`
