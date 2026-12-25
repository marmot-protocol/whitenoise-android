# NotificationBehindAppLockCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/NotificationBehindAppLockCoverageTest.kt)

## Invariant

App Lock never stops a message from notifying. After the user leaves the lock screen without unlocking, messages notify as they do after leaving the unlocked app, and returning still asks to unlock. While the lock screen is in front, a message is announced without its text, including one for the chat behind it. Mutes still apply, and notification actions stay locked.

## Owning primitive or boundary

`AppLockController.coversApp`, read by `LocalNotificationPolicy.shouldPost`, `isNotificationGenerationPostAllowed` and `writeInitialNotification`
