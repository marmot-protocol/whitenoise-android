# TtsSpeakerAnnouncementCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/tts/TtsSpeakerAnnouncementCoverageTest.kt)

## Invariant

Only an authoritative two-member roster enables body-first, stable-speaker-change narration; audible identity survives navigation, pause, paging and auto-read.

## Owning primitive or boundary

`audio/tts/TtsPlaybackQueue.kt`, `audio/tts/TtsQueuePreparation.kt`
