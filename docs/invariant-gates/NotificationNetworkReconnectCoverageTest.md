# NotificationNetworkReconnectCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationNetworkReconnectCoverageTest.kt)

## Invariant

Only a settled validated offline-to-online edge reconnects the notification runtime, independent of push-wake markers.

## Owning primitive or boundary

Notification network reconnect coordinator
