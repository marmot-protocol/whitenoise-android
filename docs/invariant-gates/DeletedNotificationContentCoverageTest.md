# DeletedNotificationContentCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/DeletedNotificationContentCoverageTest.kt)

## Invariant

Every notification content write, including a new one, rechecks the removal fence in its final-write callback, and grouping adopts only current legacy payloads. Retraction, entry stamps and stale-snapshot filtering are owned by `NotificationContentRetractionTest`, `NotificationDeletedContentTest`, `NotificationReactionRemovalRaceTest` and `NotificationStaleContentSnapshotTest`.

## Owning primitive or boundary

`state/AppState.kt` notification writes and `notifications/NotificationGroupReconciler.kt` legacy adoption
