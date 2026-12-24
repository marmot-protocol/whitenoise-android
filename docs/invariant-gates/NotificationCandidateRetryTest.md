# NotificationCandidateRetryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/NotificationCandidateRetryTest.kt)

## Invariant

A notification whose read state cannot be read is not posted. While one of 64 places is free, the state is read again up to four times, and the first read that succeeds decides. After that, or when no place is free, the notification is withheld.

## Owning primitive or boundary

`postInitialNotificationUpdate` in `state/NotificationCandidateRetry.kt`
