# AccountSwitchPerformanceCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AccountSwitchPerformanceCoverageTest.kt)

## Invariant

Every account-switch stage the trace emits maps to a closed WNPerf phase, so release diagnostic sessions measure the same stages debug builds log.

## Owning primitive or boundary

`state/AccountSwitchPerformance.kt` and the account-switch trace in `state/AppState.kt`, `state/ChatsController.kt` and `state/ChatsControllerInitialMembers.kt`
