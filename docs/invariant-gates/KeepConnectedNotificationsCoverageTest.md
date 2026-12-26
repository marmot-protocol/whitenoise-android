# KeepConnectedNotificationsCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/KeepConnectedNotificationsCoverageTest.kt)

## Invariant

Android never starts or keeps Keep connected on its own unless the person chose it and Android shows White Noise's notifications: the permission is granted and the app's notifications are on in system settings, which below Android 13 is the only check. A reboot or an app update does not start it, a sticky restart ends at once, and a push wake or token sync ends instead of staying as a kept connection. Losing the permission while the app is open stops a running connection, and so does switching the app's notifications off below Android 13, which the app reads off the main thread and reconciliation then reads without suspending. That read only stops or resumes the kept connection and never takes over the delivery choice. Returning to the app reconciles and resumes the connection only after a fresh read, which finishes before reconciliation begins, and choosing Local reads the switch afresh before any transport changes, so neither trusts a read that predates a change in Android's settings. The choice itself stays, so allowing notifications brings the connection back. [KeepConnectedNotificationsRefusalTest](../../app/src/test/java/dev/ipf/whitenoise/android/state/KeepConnectedNotificationsRefusalTest.kt) proves the stop, the refusal, the untouched delivery choice and the return with the kept choice.

## Owning primitive or boundary

`canKeepConnected` in `notifications/BackgroundConnectionPolicy.kt`, asked by `BackgroundConnectionBootReceiver`, `NotificationStreamForegroundService.runSupervisedBootstrap` and `NotificationBootstrapHost.keepConnectedMayRun`, `LocalNotificationAvailability`, `localNotificationsShown`, `readLocalNotifications`, `reconcileAfterNotificationRead`, `notificationsShownNow` and `modeCanRun` in `state/LocalNotificationAvailability.kt` and `state/NotificationDeliveryController.kt`, and `pauseNotificationDeliveryReconciliation` in `state/NotificationDeliveryControllerNativePushSync.kt`
