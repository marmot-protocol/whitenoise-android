# VoiceTranscriptionPlaybackCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/VoiceTranscriptionPlaybackCoverageTest.kt)

## Invariant

Preparing, retiring or replacing a voice note's playback copy never restarts its running transcription, which keeps the audio copy it started with and deletes only its own when it ends. While its row stays on screen, a failed one runs once more for a newly prepared copy, also when that copy arrives in the same frame as the failure. When a recognition starts again, a cancelled one that ends late leaves the progress of its replacement visible.

A failed attempt does not run again when the same row scrolls away and back. An automatic failure stays quiet, and a requested one keeps its guidance. Tapping Transcribe or Retry starts one new attempt. A request interrupted before it finishes resumes when the row returns. A manual request takes precedence over waiting automatic ones after the active recognition finishes. [Queue coverage](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/ReceivedVoiceTranscriptsTest.kt)

## Owning primitive or boundary

`ui/conversation/media/AudioTranscription.kt`, `ui/conversation/media/VoiceTranscripts.kt` and `ui/conversation/media/EphemeralPlaybackLifecycle.kt`
