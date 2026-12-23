# AmberSignInBoundaryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AmberSignInBoundaryTest.kt)

## Invariant

An Amber sign-in falls back to legacy login only on MDK's explicit legacy refusal, and any other failure leaves existing accounts unchanged.

## Owning primitive or boundary

`state/AppIdentityImport.kt` Amber login
