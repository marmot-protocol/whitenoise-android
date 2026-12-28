# NotificationGroupSystemTextCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationGroupSystemTextCoverageTest.kt)

## Invariant

Group system events use the localized summary copy and keep an unresolved actor unnamed. `NotificationFirstPostIntegrationTest` owns the structured text and conversation title of system rows.

## Owning primitive or boundary

`state/NotificationFirstPostResolution.kt`
