# AgentManySessionsStopTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentManySessionsStopTest.kt)

## Invariant

An agent can work in several sessions, and its Stop and status always agree on which turn is running. An expired turn that the chat no longer shows is no work, even while MDK still stores it: it hides no other session's Stop, and an agent with only that turn reads Ready in the menu and Idle in the details from the moment it expires. An expired turn that the chat still shows counts until the chat hides it.

## Owning primitive or boundary

`mergeAgentTurns` and `rememberDisappearedTurns` in `ui/conversation/agent/AgentComposerStop.kt`, and `openTurnBehind` in `state/AgentRowLookup.kt`
