# StartupProfileRecoveryCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/StartupProfileRecoveryCoverageTest.kt)

## Invariant

A profile whose setup requires recovery or cannot be read cannot strand healthy profiles at startup. A sole blocked profile remains available in the saved-profile chooser. A cold notification does not divert startup into an unfinished profile. [`AccountWipeMemberMuteRetentionTest`](../../app/src/test/java/dev/ipf/whitenoise/android/state/AccountWipeMemberMuteRetentionTest.kt) exercises the equivalent post-wipe landing.

## Owning primitive or boundary

`state/AppStateBootstrapStartup.kt`, `state/SignOutOutcome.kt`, `state/AppState.kt`
