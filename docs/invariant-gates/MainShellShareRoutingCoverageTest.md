# MainShellShareRoutingCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/MainShellShareRoutingCoverageTest.kt)

## Invariant

Inbound shares persist before readiness gates and their owner acknowledges each once. Both picker paths resolve the first eligible chat beyond the loaded list. Shortcuts stay limited to retained targets.

## Owning primitive or boundary

`ui/navigation/MainShell.kt` and `ui/navigation/StagedShareChatOpen.kt`
