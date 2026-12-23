# ConversationDictationMicrophoneAccessTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationMicrophoneAccessTest.kt)

## Invariant

Global microphone mute is rejected before capture while runtime permission and soft or hard app-op denial retain their recovery paths.

## Owning primitive or boundary

`audio/AndroidConversationDictationPlatform.kt` microphone admission
