# AgentManySessionsStopTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentManySessionsStopTest.kt)

## Invariant

An agent can work in several sessions, and its status and Stop always share one choice for the running turn: the last turn of each session, if open and not expired. An earlier turn left open does not count once a later turn in the same session replaces it, or once its session closes. This holds after the later turn ends or expires, and after MDK prunes its row or the session's row from storage. While the chat stays open, it remembers this for every place showing the turn (status, menu, button, and details: [AgentWorkingStatusTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentWorkingStatusTest.kt), [AgentLineTurnTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentLineTurnTest.kt)) and for the check just before sending Stop ([AgentStopTargetCoverageTest](../../app/src/test/java/dev/ipf/whitenoise/android/state/AgentStopTargetCoverageTest.kt)). The chat does not offer the earlier turn's Stop again. The earlier turn runs again only if a history read finds MDK still stores the row that ended it but no longer counts that row as ending it (later turn deleted or session open again). An expired turn that the chat no longer shows does not count as work, even while MDK still stores it. It does not hide another session's Stop, and an agent with only that turn reads Ready in the menu and Idle in the details from the moment it expires. An expired turn that the chat still shows counts until the chat hides it. If a turn expires while a history read is still in progress, one more read follows so another session's running turn is found. Whether the viewer may send controls decides only whether Stop is offered, not the status; a viewer who may not send still sees Working. Approvals and questions that are waiting still come before Working.

## Owning primitive or boundary

`mergeAgentTurns` and `rememberWorkingAgentTurns` in `ui/conversation/agent/AgentComposerStop.kt`, `ui/conversation/agent/AgentOverTurns.kt`, and `openTurnBehind` in `state/AgentRowLookup.kt`
