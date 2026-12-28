# NotificationMarkReadRetryCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationMarkReadRetryCoverageTest.kt)

## Invariant

`markNotificationMessageReadIfAllowed` classifies read-cursor outcomes as `Marked`, `RetryableOrLocked` (`Locked` or `RetryableFailure`), or `Invalid`; `markReadAfterNotificationSend` enqueues a durable cursor-only `NotificationMarkReadWorker` (`dismissCard = false`, `MARK_READ` kind) whenever a valid target returns `RetryableOrLocked` after an accepted notification Reply, Reply replay, or Quick-Reaction while scoping teardown suppression strictly to the departing account (or all accounts during full erase-all-app-data) and stopped workers so another signed-in account's retry still queues during an active-account wipe, preserves newer conversation cards and sibling notifications across both reply cleanup and follow-up retry execution, skips enqueue on `Marked` or `Invalid`, propagates cancellation, and `NotificationMarkReadWorker` fails invalid targets immediately across locked and startup-failure states without burning retry attempts (#5389).

## Owning primitive or boundary

`state/AppStateNotificationReply.kt` `markNotificationMessageReadIfAllowed` and `isNotificationMarkReadRetrySuppressed`, `state/AppAccountSessionCoordinator.kt` `AccountTeardownSuppression`, `state/PinnedShortcutLifecycle.kt` `withRevokedPinnedTarget`, `state/EraseAllAppData.kt` `eraseEveryAccount`, `notifications/NotificationMarkReadWorker.kt` `NotificationMarkReadOutcome`, `doWork` and `markReadAfterNotificationSend`, `notifications/NotificationReplyWorker.kt` `completedReplyResult`, `notifications/NotificationReactionWorker.kt` `completedReactionResult`
