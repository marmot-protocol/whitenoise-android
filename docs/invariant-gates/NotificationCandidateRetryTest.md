# NotificationCandidateRetryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/NotificationCandidateRetryTest.kt)

## Invariant

A notification whose read state cannot be read is not posted, and is not dropped either: the state is read again later, and that read decides.

## Owning primitive or boundary

`postInitialNotificationUpdate` in `state/NotificationCandidateRetry.kt`
