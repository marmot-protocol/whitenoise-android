# VoicePlaybackAudioFocusPolicyCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/VoicePlaybackAudioFocusPolicyCoverageTest.kt)

## Invariant

Transient audio-focus changes never use the user-pause path and preserve their pause, duck or gain intent.

## Owning primitive or boundary

`audio/VoicePlaybackController.kt`
