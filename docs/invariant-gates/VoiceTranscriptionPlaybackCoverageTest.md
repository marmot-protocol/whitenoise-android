# VoiceTranscriptionPlaybackCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/VoiceTranscriptionPlaybackCoverageTest.kt)

## Invariant

Preparing, retiring or replacing a voice note's playback copy never restarts its running transcription, which keeps the audio copy it started with and deletes only its own when it ends. While its row stays on screen, a failed one runs once more for a newly prepared copy, also when that copy arrives in the same frame as the failure. When a recognition starts again, a cancelled one that ends late leaves the progress of its replacement visible.

A failed attempt does not run again when the same row scrolls away and back. An automatic failure stays quiet, and a requested one keeps its guidance. Tapping Transcribe or Retry starts one new attempt. A request interrupted before it finishes resumes when the row returns. A manual request takes precedence over waiting automatic ones after the active recognition finishes. [Queue coverage](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/ReceivedVoiceTranscriptsTest.kt)

An automatic attempt waits while in-app dictation is active and starts when it ends, also after a failure or an account switch. A manual request does not wait for dictation. The button beside the message is off while an attempt only waits, so a tap starts it at once, and a tap during a running recognition still cancels it. [Button coverage](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/VoiceTranscriptionDictationButtonTest.kt) When the speech provider refuses an automatic attempt because it is busy, that refusal is not kept, so the row tries again when it returns.

An attempt prepares its decrypted copy only once the recognizer is its own, so it holds none while it waits for dictation, for a manual request or for another recognition. When dictation or a manual request begins during that preparation, an automatic attempt gives the copy back and waits again. [Copy coverage](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/VoiceTranscriptionCopyLifetimeTest.kt)

## Owning primitive or boundary

`ui/conversation/media/AudioTranscription.kt`, `ui/conversation/media/VoiceTranscripts.kt`, `state/AppConversationDictation.kt` and `ui/conversation/media/EphemeralPlaybackLifecycle.kt`
