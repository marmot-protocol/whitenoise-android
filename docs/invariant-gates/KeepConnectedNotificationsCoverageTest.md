# KeepConnectedNotificationsCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/KeepConnectedNotificationsCoverageTest.kt)

## Invariant

Android never starts or keeps Keep connected on its own unless the person chose it and Android shows White Noise's notifications: the permission is granted and the app's notifications are on in system settings, which below Android 13 is the only check. A reboot or an app update does not start it, a sticky restart ends at once, and a push wake or token sync ends instead of staying as a kept connection. Losing the permission, or below Android 13 switching the app's notifications off, stops a running connection when the app is next open, and the choice itself stays, so allowing notifications brings the connection back. [KeepConnectedNotificationsRefusalTest](../../app/src/test/java/dev/ipf/whitenoise/android/state/KeepConnectedNotificationsRefusalTest.kt) proves the stop and the kept choice.

## Owning primitive or boundary

`canKeepConnected` in `notifications/BackgroundConnectionPolicy.kt`, asked by `BackgroundConnectionBootReceiver`, `NotificationStreamForegroundService.runSupervisedBootstrap` and `NotificationBootstrapHost.keepConnectedMayRun`, and `notificationsShown`, `pauseOrDropStaleReconciliation` and `pauseNotificationDeliveryReconciliation` in `state/NotificationDeliveryControllerNativePushSync.kt`
