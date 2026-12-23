# NotificationPushWakeDrainCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationPushWakeDrainCoverageTest.kt)

## Invariant

A push wake records durable catch-up first, holds its wake lock until the notification drain completes, and delegates foreground bootstrap orchestration to `NotificationBootstrapCoordinator` and `NotificationRuntimeSupervisor.superviseAttempt` so failed or backoff-deferred push wakes check both in-memory and off-main durable native-push sync flags, hand off queued Keep Connected, capability-fallback, and native-push sync work to the 4-attempt supervisor, clear cached fallback readiness and invalidate previously acknowledged generations in AppState across intermediate handoffs while retaining pending requests, and notify `capabilityFallbackRequests.onRuntimeUnavailable()` plus release the foreground connection on terminal failure.

## Owning primitive or boundary

Push-wake bootstrap and drain owner
