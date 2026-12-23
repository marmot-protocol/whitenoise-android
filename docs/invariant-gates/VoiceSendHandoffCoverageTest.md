# VoiceSendHandoffCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/VoiceSendHandoffCoverageTest.kt)

## Invariant

A reviewed voice note has one owner. The review releases it in the same turn it is seeded and passes no durable callback, for replies too; every review action is gated on `!sending`; sending renders a visible indicator on the review and the pending bubble, not only semantics.

## Owning primitive or boundary

`sendVoiceAttachment` in `ui/conversation/ConversationMediaSender.kt`, `ui/conversation/composer/VoiceReviewActions.kt`, `discardByUser` in `ui/conversation/composer/VoiceRecordingReview.kt`, `VoiceAttachmentContent` in `ui/conversation/media/MediaVoice.kt` and `ui/conversation/messages/PendingVoiceAttachments.kt`
