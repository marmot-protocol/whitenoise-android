# NotificationPerformanceEvalTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/NotificationPerformanceEvalTest.kt)

## Invariant

Incoming notification receipt collapses duplicate per-update FFI reads under the first-post budget, warm push-wake catch-up starts without waiting on push-token sync, notification tap-to-open renders zero full-screen or transcript loading spinners, foreground maintenance defers until the notification route's first frame while App Lock keeps cold-start account isolation, and cold-start message notifications activate their target account directly with target-first preloading.

## Owning primitive or boundary

`state/NotificationUpdateReadScope.kt`, `state/NotificationOpenPriorityCoordinator.kt`, `state/AppStateBootstrapStartup.kt`, `ui/navigation/NotificationOpenRouteState.kt`, `ui/navigation/NotificationOpenRouter.kt`, `ui/conversation/ConversationTranscriptContent.kt`, `ui/conversation/ConversationTranscriptReveal.kt`
