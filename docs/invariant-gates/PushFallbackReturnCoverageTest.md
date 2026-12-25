# PushFallbackReturnCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/PushFallbackReturnCoverageTest.kt)

## Invariant

A move from Push to the background connection that the user did not make is temporary. When Push works again, delivery returns to it, also after the app's process ended. A background connection the user chose stays, also when an account that is no longer signed in had fallen back from Push. The working connection stops only after Push is registered.

## Owning primitive or boundary

`rememberPushBeforeFallback` and `connectionReplacesPush` in `state/NotificationDeliveryControllerPushFallback.kt`, used by `NotificationDeliveryController.reconcileNotificationDeliveryMode` and `notificationDeliveryActivationPlan`
