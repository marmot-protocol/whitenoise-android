# BackgroundConnectionResumeCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/BackgroundConnectionResumeCoverageTest.kt)

## Invariant

App return never re-enters `onStartCommand`, `startService` or `startForeground` while the current host already publishes the connection card with its authorized type and no bootstrap is in flight; it replays the user-owned start in-process instead, and only `onStartCommand` promotes the connection, so the replayed bootstrap cannot publish. A missing, released, capture-sharing, placeholder or in-flight host, or a non-Main caller, still queues the ordinary user-owned start; the user toggle keeps its real start, and `stop` still releases the connection and cancels a replayed bootstrap. The capability-fallback request that delivery reconcile makes on return joins the same published host on Main (it attaches its generation, joins a running bootstrap or replays one) and otherwise queues its own capability-fallback start. A configuration change redraws a published card through the notification manager, without a foreground start; a released host is not redrawn.

## Owning primitive or boundary

`NotificationStreamForegroundService.resume`, `NotificationStreamForegroundService.startCapabilityFallback`, `ConversationForegroundRecord.connectionPublished` and `WhiteNoiseAppState.setAppInForeground`
