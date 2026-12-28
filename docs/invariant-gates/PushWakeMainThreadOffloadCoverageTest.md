# PushWakeMainThreadOffloadCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/PushWakeMainThreadOffloadCoverageTest.kt)

## Invariant

Unlock (`resumePushWakeEpisodeFromLifecycle`), connectivity/drain scheduling (`schedulePendingPushWakeCatchUpDrain`), independent drain completion follow-up (`drainJob.invokeOnCompletion`), reconnect recovery ownership (`noteNetworkRecoveryAttempt`), and foreground FCM delivery-mode configuration/rollback (`configureNativeDeliveryForAccount`, `rollbackNativePushMode`) never acquire `PushTokenStore.LOCK` or read push storage synchronously on Main; reads run on `pushWakeStorageDispatcher`, stale runtime/account/recovery owners are discarded after suspension, reconnect revalidates eligibility after suspended `onRecoveryAttemptStarted`, and non-cancellation drain failures still schedule follow-up for newer wakes (#5388).

## Owning primitive or boundary

`state/PushWakeRecoveryController.kt`, `state/NotificationNetworkRecovery.kt`, `state/NotificationDeliveryControllerModeSelection.kt`, `state/NotificationDeliveryControllerModeRollback.kt`
