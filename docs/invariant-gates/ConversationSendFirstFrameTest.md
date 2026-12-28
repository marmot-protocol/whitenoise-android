# ConversationSendFirstFrameTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/ConversationSendFirstFrameTest.kt)

## Invariant

The real conversation publishes an accepted Send on its first frame. Empty-composer clipboard Paste and subsequent draft persistence do not focus the editor or request the keyboard; Send remains usable, and typing Paste preserves the existing focus and keyboard.

## Owning primitive or boundary

`ui/conversation/ConversationScreen.kt` local draft writer and composer entry-autofocus owner
