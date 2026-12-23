# AndroidTtsPlaybackCheckTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/tts/AndroidTtsPlaybackCheckTest.kt)

## Invariant

A voice check that has to read the playback connection waits for silence and, with an applied voice, loads the voice list once. A removed, twice-listed or network-only voice is refused. One check covers only sentences already waiting when the voice is read, including the one the queue submits as the last utterance ends, up to the queue's look-ahead, and a stop, a language change or a changed speech provider ends that cover.

## Owning primitive or boundary

`AndroidTtsSpeechEngine.speak`, `PlaybackVoiceCheck` and `stillListsOffline`
