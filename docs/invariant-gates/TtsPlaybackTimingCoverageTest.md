# TtsPlaybackTimingCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/tts/TtsPlaybackTimingCoverageTest.kt)

## Invariant

Word highlighting and message progress never advance from elapsed time without native playback ranges; missing timing retains sentence fallback across queue changes.

## Owning primitive or boundary

`audio/tts/TtsController.kt` native range and queue lifecycle
