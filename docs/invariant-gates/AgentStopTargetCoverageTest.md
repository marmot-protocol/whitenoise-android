# AgentStopTargetCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AgentStopTargetCoverageTest.kt)

## Invariant

A new Stop targets the displayed worker and first event of the current open turn. A closed session refuses Stop. An independent session or a subagent task cannot mask a turn. A turn can be stopped before a session row exists.

## Owning primitive or boundary

`state/ConversationControllerAgentRequests.kt` and `ui/conversation/agent/AgentRequestSender.kt`
