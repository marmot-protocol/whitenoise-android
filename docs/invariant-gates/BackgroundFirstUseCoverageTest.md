# BackgroundFirstUseCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/BackgroundFirstUseCoverageTest.kt)

## Invariant

Compose state that belongs to the whole app and that background work can use first exists before any screen composes. A composition that began earlier can then read saved agent targets, hidden-message recovery and the invite runtime signal while a background thread uses them for the first time. A new registry that creates a holder for `WhiteNoiseAppState` on first use fails the gate until its creating thread is reviewed.

## Owning primitive or boundary

`state/BlockList.kt` `RuntimeMirrors`, `state/AppState.kt` `runtimeMirrors`
