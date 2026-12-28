# VoicePlaybackHiddenProgressTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/VoicePlaybackHiddenProgressTest.kt)

## Invariant

A playing voice note's position is read for display only while the app is visible. Playback, pausing, seeking and the move to the next note never depend on those reads, and the exact position shows as soon as the app returns.

## Owning primitive or boundary

`VoicePlaybackController.appVisible` in `audio/VoicePlaybackController.kt`, set by the started-activity tracker in `WhiteNoiseApplication.kt`
