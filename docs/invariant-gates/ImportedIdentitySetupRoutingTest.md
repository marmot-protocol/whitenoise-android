# ImportedIdentitySetupRoutingTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ImportedIdentitySetupRoutingTest.kt)

## Invariant

Imported identities keep MDK's pending setup and recovery admission. An accepted interactive Amber setup never reaches legacy login, the legacy Amber login re-registers its signer for the new account before activation, and production nsec import falls back to legacy login only on MDK's explicit legacy refusal.

## Owning primitive or boundary

`state/AppIdentityImport.kt` import, Amber login and activation path
