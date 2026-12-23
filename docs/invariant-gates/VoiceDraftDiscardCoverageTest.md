# VoiceDraftDiscardCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/VoiceDraftDiscardCoverageTest.kt)

## Invariant

Leave, Delete, Forget and confirmed eviction release both capture owners. Wipe stops capture before transport and clears drafts only after confirmed removal. Discard and Record Again clear the review only after durable consumption of its exact take.

## Owning primitive or boundary

`state/AppStateCaptureOwners.kt`, `state/GroupLocalRemoval.kt` and `ui/conversation/composer/VoiceRecordingReview.kt`
