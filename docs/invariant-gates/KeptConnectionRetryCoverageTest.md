# KeptConnectionRetryCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/KeptConnectionRetryCoverageTest.kt)

## Invariant

A failure never switches off a background connection the user chose. When its quick attempts are used up, the service stays and tries again later, whoever started it, also after one of several accounts is removed. This holds while Android shows the app's notifications, see [KeepConnectedNotificationsCoverageTest](KeepConnectedNotificationsCoverageTest.md). When Android refuses the service, the saved choice stays on for the next start. Until the connection runs, notification settings say that it does not, and they stop saying so as soon as it recovers by itself.

## Owning primitive or boundary

`decideNotificationRuntimeBootstrap` and `NotificationBootstrapCoordinator` in `notifications/NotificationRuntimeSupervisor.kt`, `notifications/NextConnectionRound.kt`, and `NotificationDeliveryController.backgroundConnectionStalled`
