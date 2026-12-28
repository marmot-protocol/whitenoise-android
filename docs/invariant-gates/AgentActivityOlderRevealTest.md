# AgentActivityOlderRevealTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentActivityOlderRevealTest.kt)

## Invariant

CON-113. After an Older page in Agent activity keeps the previous top row loaded, the list scrolls so the older rows above that row come into view. When the page drops that row, the list stays where it moved to.

## Owning primitive or boundary

`ui/conversation/agent/AgentActivityOlderReveal.kt` (`RevealOlderRows`, `OlderPageReveal`)
