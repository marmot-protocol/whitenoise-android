# TtsStartupDiscoveryCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/TtsStartupDiscoveryCoverageTest.kt)

## Invariant

Creating the app state and bootstrapping to Ready leave text-to-speech undiscovered and unbound.

## Owning primitive or boundary

`state/AppState.kt` startup and `state/AppReadAloud.kt` TTS discovery
