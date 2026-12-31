# AgentManySessionsStopTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentManySessionsStopTest.kt)

## Invariant

An agent can work in several sessions, and its status and Stop always share one choice for the running turn: the last turn of each session, if open and not expired. An earlier turn left open in the same session does not count once a later turn replaces it, even after the later turn ends or expires, and the chat does not offer the earlier turn's Stop again. An expired turn that the chat no longer shows does not count as work, even while MDK still stores it. It does not hide another session's Stop, and an agent with only that turn reads Ready in the menu and Idle in the details from the moment it expires. An expired turn that the chat still shows counts until the chat hides it. If a turn expires while a history read is still in progress, one more read follows so another session's running turn is found. Whether the viewer may send controls decides only whether Stop is offered, not the status; a viewer who may not send still sees Working. Approvals and questions that are waiting still come before Working.

## Owning primitive or boundary

`mergeAgentTurns` and `rememberWorkingAgentTurns` in `ui/conversation/agent/AgentComposerStop.kt`, and `openTurnBehind` in `state/AgentRowLookup.kt`
