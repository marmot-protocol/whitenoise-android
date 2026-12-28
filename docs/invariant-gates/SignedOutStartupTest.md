# SignedOutStartupTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/SignedOutStartupTest.kt)

## Invariant

Implicit startup restores only native signed-in profiles; retained signed-out identities stay on onboarding until explicit reactivation.

## Owning primitive or boundary

`state/AppState.kt` bootstrap and retained-profile reactivation
