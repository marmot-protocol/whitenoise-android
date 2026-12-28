# AppUpdateAdmissionCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/updates/AppUpdateAdmissionCoverageTest.kt)

## Invariant

Startup, lifecycle and WorkManager update checks share distribution/network admission, persisted success and failure intervals, and one in-flight fetch; only explicit Check now bypasses automatic timing. Fixture platform-service opt-out also disables lifecycle update fetches.

## Owning primitive or boundary

`updates/AppUpdateRepository.kt`, `updates/AppUpdateAdmission.kt`, `updates/AppUpdateWorker.kt` and `state/AppState.kt`
