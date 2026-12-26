# KeepConnectedNotificationsCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/KeepConnectedNotificationsCoverageTest.kt)

## Invariant

Android never starts or keeps Keep connected on its own unless the person chose it and Android shows White Noise's notifications: the permission is granted and the app's notifications are on in system settings, which below Android 13 is the only check. A reboot or an app update does not start it, a sticky restart ends at once, and a push wake or token sync ends instead of staying as a kept connection. Losing the permission while the app is open stops a running connection, and the choice itself stays, so allowing notifications brings the connection back. [NotificationDeliveryModeRecoveryTest](../../app/src/test/java/dev/ipf/whitenoise/android/state/NotificationDeliveryModeRecoveryTest.kt) (`foregroundPermissionLossStopsKeepConnectedAndKeepsTheChoice`) proves the stop and the kept choice.

## Owning primitive or boundary

`canKeepConnected` in `notifications/BackgroundConnectionPolicy.kt`, asked by `BackgroundConnectionBootReceiver`, `NotificationStreamForegroundService.runSupervisedBootstrap` and `NotificationBootstrapHost.keepConnectedMayRun`, and `pauseNotificationDeliveryReconciliation` in `state/NotificationDeliveryControllerNativePushSync.kt`
