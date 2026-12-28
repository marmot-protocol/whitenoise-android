# VoiceReviewRecoveryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/VoiceReviewRecoveryTest.kt)

## Invariant

A refused recording start keeps recovery retry and dismissal available; successful retry commits once and removed owners cannot start.

## Owning primitive or boundary

`ui/conversation/composer/VoiceReviewRecoveryMarker.kt`
