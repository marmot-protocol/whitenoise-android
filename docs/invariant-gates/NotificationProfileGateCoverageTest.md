# NotificationProfileGateCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationProfileGateCoverageTest.kt)

## Invariant

An active notification profile is the final gate of the shared post decision, so first posts, redacted retries, generation fences and late enrichment all honour it and it can only hold back what the local policy allowed.

## Owning primitive or boundary

`state/AppStateNotificationMutes.kt` `shouldPostNotification`
