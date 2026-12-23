# PushTokenRefreshIntegrationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/PushTokenRefreshIntegrationTest.kt)

## Invariant

Token rotations retain their own completion handle after finishing; registration respects current callback ownership and confirmed storage cleanup.

## Owning primitive or boundary

`state/AppState.kt` token rotation and native push registration
