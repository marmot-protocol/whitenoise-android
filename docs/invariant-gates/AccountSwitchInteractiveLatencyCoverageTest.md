# AccountSwitchInteractiveLatencyCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AccountSwitchInteractiveLatencyCoverageTest.kt)

## Invariant

A quick account switch publishes the target without waiting for a decoder worker to start; only avatars a running worker can decode hold its first frame, and the full snapshot path keeps its wait.

## Owning primitive or boundary

`state/FirstFrameDurableAvatars.kt` and `state/AccountSwitchLocalSnapshot.kt` preload plan, `media/sandbox/MediaDecodeTransport.kt` readiness
