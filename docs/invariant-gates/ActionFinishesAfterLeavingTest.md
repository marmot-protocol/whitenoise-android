# ActionFinishesAfterLeavingTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/ActionFinishesAfterLeavingTest.kt)

## Invariant

These choices finish after their page closes: Hide on the sign-in warning, Dismiss and Show dismissed warnings on relay warnings, Stop waiting on an unfinished chat upgrade, and answering a contact key notice. Resume delivery and the period in the diagnostics settings do the same. A failed Hide is still reported.

## Owning primitive or boundary

`WhiteNoiseAppState.launchMutation` and `mutationsScope` in `state/AppState.kt`
