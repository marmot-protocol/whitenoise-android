# NotificationReplyWorkerCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationReplyWorkerCoverageTest.kt)

## Invariant

Notification-reply recovery resends only on a definitive miss, never on indeterminate evidence.

## Owning primitive or boundary

Notification reply worker recovery
