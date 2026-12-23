# NotificationConversationOpenCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/NotificationConversationOpenCoverageTest.kt)

## Invariant

Notification opens keep their deciding account, publish routes after card dismissal and invalidate replaced visibility requests, and process-scoped route work checks the live request and runtime and releases only the first-frame gate it began.

## Owning primitive or boundary

Notification open seam in `ui/navigation` (`NotificationOpenRouter` and its injected shell port)
