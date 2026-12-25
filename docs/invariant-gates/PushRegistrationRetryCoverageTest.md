# PushRegistrationRetryCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/PushRegistrationRetryCoverageTest.kt)

## Invariant

A new push token is offered to every account in each round, so one failing account costs no other its registration. A registration that keeps failing is retried without opening the app, only over a network, at an interval that doubles up to five hours. The retries end when every account is registered or none wants Push. A retry left waiting by a finished sync never holds back the next one. A token replaced while a retry waits or runs gets its own request and cannot be acknowledged by the older one.

## Owning primitive or boundary

`syncNativePushRegistrationForAccountsLocked` in `state/NotificationDeliveryControllerNativePushSync.kt`, `executeNativePushRegistrationSyncWork` and `NativePushRegistrationSyncScheduler` in `notifications/NativePushRegistrationSyncWorker.kt`
