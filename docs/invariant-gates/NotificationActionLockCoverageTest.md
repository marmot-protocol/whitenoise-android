# NotificationActionLockCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationActionLockCoverageTest.kt)

## Invariant

Direct reply and picture reaction chips require authentication. Mark read uses a background broadcast on regular and hidden cards so the shade stays open. The receiver refuses all three actions while locked, names the device lock, clears any reply spinner and queues no work. A blocked Mark read keeps the unlock instruction for that lock on the live card. An unlocked device queues them as before, and once admitted while unlocked, background reply and reaction workers still execute while the device is locked when App Lock is off.

## Owning primitive or boundary

`notifications/NotificationActionReceiver.kt` `launchActionOrchestration` and `isNotificationDeviceLocked`, `NotificationInteractionFactory.replyNotificationAction` and `markReadNotificationAction`, `AppLockController.notificationActionsAllowed`
