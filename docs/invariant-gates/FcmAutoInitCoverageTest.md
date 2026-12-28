# FcmAutoInitCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/FcmAutoInitCoverageTest.kt)

## Invariant

Firebase Messaging auto-init stays off in every shipped manifest, so no FCM token is requested at process start. Only the delivery controller turns it on: a sync turns it on immediately before it reads a token for an account that already uses native push, unless a native-push enable that can still roll back is open, and a new Push selection or per-account enable reads its token with it off and turns it on only once the whole change commits. Leaving native push for every account, a failed or cancelled change, and removing the last signer turn it off; removing the last account durably invalidates the FCM token via `deleteToken()` and blocks subsequent token reads until deletion completes. `FcmAutoInitDeliveryTest` and `FcmAutoInitSignOutTest` drive the same rules through the controller.

## Owning primitive or boundary

`app/src/main/AndroidManifest.xml`, `state/NotificationDeliveryControllerNativePushSync.kt` `fetchFcmTokenOrNull`, `state/NotificationDeliveryControllerFcmAutoInit.kt` `forgetFcmTokenAfterLastAccount`, `state/NotificationDeliveryControllerModeSelection.kt` and `NativePushFallbackPlatform`
