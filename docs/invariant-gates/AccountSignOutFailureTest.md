# AccountSignOutFailureTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AccountSignOutFailureTest.kt)

## Invariant

A lost native sign-out reply permits host deactivation only after durable native signed-out status is observed; UI feedback and cold startup agree; a remaining signed-in account takes over without the signed-out welcome rendering.

## Owning primitive or boundary

`state/AppState.kt` sign-out completion, the `ui/onboarding/OnboardingScreen.kt` route and `ui/settings/AccountWipeAndSignOut.kt` feedback
