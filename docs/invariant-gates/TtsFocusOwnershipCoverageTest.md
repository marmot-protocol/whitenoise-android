# TtsFocusOwnershipCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/tts/TtsFocusOwnershipCoverageTest.kt)

## Invariant

Read-aloud audio focus loss and owner surrender go through the same preparation-aware silencer as a headphone disconnect: a first start still preparing is cancelled, a session parked for a seek pauses, and a seek loading across the interruption cannot resume speech.

## Owning primitive or boundary

`audio/tts/TtsController.kt` focus callbacks and `silencePlayback`
