# BackgroundFirstUseCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/BackgroundFirstUseCoverageTest.kt)

## Invariant

A screen can read Compose state that background work was the first to create, even when the screen began drawing earlier. App-wide holders, and `MdkReferenceDecoder`, which creates state as it loads, exist before any screen composes. State made later for one chat or profile is created through `createStateForRunningScreens`. Clearing a draft creates no state. A new registry that creates a holder for `WhiteNoiseAppState` on first use, or a new lazy field of the app state or the application that creates Compose state, fails the gate until its creating thread is reviewed.

## Owning primitive or boundary

`core/BackgroundCreatedState.kt` `createStateForRunningScreens`, `state/BlockList.kt` `RuntimeMirrors`, `state/AppState.kt` `runtimeMirrors` and `accountSetup`, `WhiteNoiseApplication.kt` `customEmojiStore`
