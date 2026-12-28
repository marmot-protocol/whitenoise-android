# AccountSessionModelCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AccountSessionModelCoverageTest.kt)

## Invariant

Account selection, sign-out and the automatic switch after it follow every transition of their TLA+ model in [`formal/account-session`](../../formal/account-session/README.md): only the newest request restores and publishes an account, never one that is signed out, being signed out or prepared on a replaced runtime; each refresh after activation stops once its account or runtime is replaced; and the automatic successor never overrides an account the user picked during the sign-out. The model checker proves these properties within the stated bounds; this test replays each checked transition against the production coordinator, so a change to its ordering that leaves the model fails here. Native calls are fakes, and the sign-out caller copies the order of `signOutActiveAccount`.

## Owning primitive or boundary

`activate`, `activateAfterSignOutIfCurrent`, `retireSelectionsForSignOut`, `refreshAfterSignOut` and their `ActivationWork` steps in `state/AppAccountSessionCoordinator.kt`, called by `signOutActiveAccount` in `state/AppState.kt`
