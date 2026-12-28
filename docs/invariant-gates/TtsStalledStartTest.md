# TtsStalledStartTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/tts/TtsStalledStartTest.kt)

## Invariant

A stuck platform language call leaves speech preparation workers free, and stopped or superseded starts cannot reach playback when it clears.

## Owning primitive or boundary

`audio/tts/TtsStartPreflight.kt` and `AndroidTtsSpeechEngine.kt`
