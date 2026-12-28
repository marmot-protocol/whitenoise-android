# SignInAlertPermissionGrantCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/SignInAlertPermissionGrantCoverageTest.kt)

## Invariant

A sign-in or compromise notice held back while Android refused notifications posts once when a permission refresh finds them allowed, with the event stream still open, including when notifications were turned off and on while the app kept its cached state. Below Android 13, a notice found while White Noise's notifications are switched off in system settings is held back and posts once they are switched on, switching them on also reads and posts a notice the app never saw while they were off, and refreshes while they stay off re-read nothing. Repeated refreshes post nothing more, and a resolved warning or signed-out account stays absent.

## Owning primitive or boundary

`notificationsAllowed` in `notifications/NotificationPermission.kt`, `postReview` and `postCompromise` in `notifications/SignInAlertNotifier.kt`, `refreshLocalNotificationPermission` in `state/NotificationDeliveryController.kt`, `retryHeldBackSignInAlerts` in `state/AppStateSignInAlerts.kt` and `noticesHeldBack` in `state/SignInAlerts.kt`
