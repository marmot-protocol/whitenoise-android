# ConversationMediaViewerSendMotionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/ConversationMediaViewerSendMotionTest.kt)

## Invariant

Idle modal visibility does not restart its transcript; active send ink and old callbacks are retired; closing cannot override independent motion suppression.

## Owning primitive or boundary

`ui/conversation/media/ConversationMediaViewerSession.kt` scoped send-motion guard
