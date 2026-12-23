# VoiceTranscriptionPlaybackCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/VoiceTranscriptionPlaybackCoverageTest.kt)

## Invariant

Preparing, retiring or replacing a voice note's playback copy never restarts its running transcription, which keeps the audio copy it started with and deletes only its own when it ends. A failed one runs once more for a newly prepared copy.

## Owning primitive or boundary

`ui/conversation/media/AudioTranscription.kt` and `ui/conversation/media/EphemeralPlaybackLifecycle.kt`
