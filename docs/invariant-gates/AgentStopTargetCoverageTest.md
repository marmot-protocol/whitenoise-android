# AgentStopTargetCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AgentStopTargetCoverageTest.kt)

## Invariant

A new Stop targets the displayed worker and first event of the current open turn. A closed session refuses Stop. An independent session or a subagent task cannot mask a turn. A turn can be stopped before a session row exists. Once the open chat knows the turn, Stop reads no older page however many messages followed it. Before it is sent, a Stop or session setting is checked against the agent's newest stored messages, so a stored replacement refuses it even while its announcement is still on the way. The session the agent settings show is the one its requests reach: the newest open session that names itself, even behind a finished or unnamed one. A request aimed at a finished, replaced or unnamed session is refused. When those messages belong to a turn or session whose row is missing, each Stop or setting looks for that row again, back to the row it targets and at most ten pages. A row missing in an earlier check never lets a later one through, and a check that the ten pages do not settle refuses the request.

## Owning primitive or boundary

`state/ConversationControllerAgentRequests.kt`, `state/AgentRowLookup.kt`, `ui/conversation/agent/AgentSessionReads.kt` and `ui/conversation/agent/AgentRequestSender.kt`
