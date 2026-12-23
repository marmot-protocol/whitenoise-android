# VoiceRecordingOwnershipCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/VoiceRecordingOwnershipCoverageTest.kt)

## Invariant

Foreground loss and microphone silencing finalize a review-only take; recording budgets warn and stop through the same owner. A discarded take's native close finishes before a replacement take opens a recorder, and only a lease no newer take holds is released.

## Owning primitive or boundary

`audio/VoiceRecordingController.kt` and `ui/conversation/composer/VoiceRecordingLifecycle.kt`
