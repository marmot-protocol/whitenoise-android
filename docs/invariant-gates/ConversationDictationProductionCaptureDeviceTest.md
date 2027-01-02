# ConversationDictationProductionCaptureDeviceTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationProductionCaptureDeviceTest.kt)

## Invariant

A dictation that uses White Noise's recorder signals microphone readiness without playing the speaker cue. The recognizer receives its opening PCM unchanged. The recorder also preserves those samples during a handoff while a previous provider-owned cue's output drains.

## Owning primitive or boundary

`audio/ConversationDictationControllerListeningCue.kt`, `audio/ConversationDictationCallerAudio.kt` and `audio/AndroidMicrophoneStartCue.kt`
