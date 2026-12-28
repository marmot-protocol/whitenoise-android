# StartupUnreadHydrationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/StartupUnreadHydrationCoverageTest.kt)

## Invariant

Startup publishes ready at the local activation boundary and defers unread hydration until after the first local frame. The deferred pass runs on the process scope and drops a replaced account snapshot. [`ScopedSettingsRecoveryTest`](../../app/src/test/java/dev/ipf/whitenoise/android/state/ScopedSettingsRecoveryTest.kt) verifies that startup tries another signed-in signing account when a confirmed wipe blocks one candidate. A newer selection owns the resulting local handoff, and post-wipe routing explains a blocked survivor.

## Owning primitive or boundary

`state/AppState.kt` bootstrap, `state/AppStateBootstrapStartup.kt`, `state/SignOutOutcome.kt`
