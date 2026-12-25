# VoiceRecordingMicrophoneCoordinatorTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/VoiceRecordingMicrophoneCoordinatorTest.kt)

## Invariant

Only one app recorder is open at a time, including when a take is cancelled while its recorder is still opening and another starts at once. The microphone lease shared with dictation stays held until the last recorder that is opening or open has closed.

## Owning primitive or boundary

`audio/VoiceRecordingController.kt` and `audio/MicrophoneCaptureCoordinator.kt`
