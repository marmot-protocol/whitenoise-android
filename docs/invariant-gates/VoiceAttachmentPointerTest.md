# VoiceAttachmentPointerTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/VoiceAttachmentPointerTest.kt)

## Invariant

A secondary click on the progress track opens the message action menu without seeking. A secondary drag cancels the click. A primary click seeks to the selected point.

## Owning primitive or boundary

`voiceSeekGesture` in `ui/conversation/media/VoiceAttachmentLayout.kt` and the message row gesture chain in `ui/conversation/messages/MessageBubble.kt`
