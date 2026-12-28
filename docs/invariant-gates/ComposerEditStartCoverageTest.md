# ComposerEditStartCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ComposerEditStartCoverageTest.kt)

## Invariant

The surface, vertical wake drift and backdrop respond while a cold keyboard wakes without changing bubble width or color before the destination is known. Width, color and position morph together once the editor destination is known. A held keyboard preserves the editor height until the returning keyboard reports its destination. The text, shell and controls share the same flight and stay above the live keyboard, including when its height changes.

## Owning primitive or boundary

`ui/conversation/ComposerEditFlightDriver.kt` (`awaitEditStart`, `runUnifiedEditFlight`, `EditFlightImeState.verticalProgress`), `ui/conversation/ComposerEditWakeLead.kt` (`editWakeSource`) and `ComposerEditMotion.drawEditFlightFrame`
