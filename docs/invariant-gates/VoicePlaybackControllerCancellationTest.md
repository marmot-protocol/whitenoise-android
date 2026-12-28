# VoicePlaybackControllerCancellationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/VoicePlaybackControllerCancellationTest.kt)

## Invariant

Playback cancelled while a clip prepares releases the prepared player, disarms the noisy listener and clears only its own loading state.

## Owning primitive or boundary

`audio/VoicePlaybackController.kt` `playLocked`
