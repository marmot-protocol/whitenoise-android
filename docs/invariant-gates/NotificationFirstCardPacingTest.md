# NotificationFirstCardPacingTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationFirstCardPacingTest.kt)

## Invariant

A conversation's first notification never waits for the app's notification rate limit, but still counts toward it. A write waits like an update when the card is already posted, when the app has a record of posting it that no dismissal has cleared, or when the tray cannot be read.

## Owning primitive or boundary

`NotificationCardPublisher.takePostSlot` and `NotificationPostPacer`.
