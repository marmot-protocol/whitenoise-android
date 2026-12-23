# NotificationProfileSingletonCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationProfileSingletonCoverageTest.kt)

## Invariant

`NotificationProfilePreferences.forContext` never holds its process-wide lock while a store loads or seeds preferences, so a stalled load for one application cannot block another application's lookup, and one application still gets one store.

## Owning primitive or boundary

`notifications/NotificationProfilePreferences.kt`
