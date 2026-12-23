# SignOutHandoverSurfaceTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/onboarding/SignOutHandoverSurfaceTest.kt)

## Invariant

The sign-out handover spinner renders as full-screen loading outside the warm-resume useful surface, also after the root composes again; only Welcome and first-run Chats report as the drawn onboarding destination.

## Owning primitive or boundary

`ui/onboarding/OnboardingScreen.kt` route and the `ui/WhiteNoiseApp.kt` onboarding branch
