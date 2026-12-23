# VoiceTranscriptionPlaybackCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/VoiceTranscriptionPlaybackCoverageTest.kt)

## Invariant

Preparing, retiring or replacing a voice note's playback copy never restarts its running transcription, which keeps the audio copy it started with and deletes only its own when it ends. A failed one runs once more for a newly prepared copy.

A failed automatic attempt stays quiet after the same row scrolls away and back. The person can still request the transcript and retry. A manual request takes precedence over waiting automatic ones after the active recognition finishes. [Queue coverage](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/ReceivedVoiceTranscriptsTest.kt)

## Owning primitive or boundary

`ui/conversation/media/AudioTranscription.kt`, `ui/conversation/media/VoiceTranscripts.kt` and `ui/conversation/media/EphemeralPlaybackLifecycle.kt`
