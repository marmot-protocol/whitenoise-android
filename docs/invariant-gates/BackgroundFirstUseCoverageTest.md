# BackgroundFirstUseCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/BackgroundFirstUseCoverageTest.kt)

## Invariant

A screen can read Compose state that background work was the first to create, even when the screen began drawing earlier. App-wide holders exist before any screen composes. State made later for one chat, draft or profile, and the state of objects that background work can load first, is created through `createStateForRunningScreens`. A new registry that creates a holder for `WhiteNoiseAppState` on first use fails the gate until its creating thread is reviewed.

## Owning primitive or boundary

`core/BackgroundCreatedState.kt` `createStateForRunningScreens`, `state/BlockList.kt` `RuntimeMirrors`, `state/AppState.kt` `runtimeMirrors`
