# AgentSessionControlsRightsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentSessionControlsRightsTest.kt)

## Invariant

Activity-history session controls enforce declared `allowsChange`, `allowsPrompt`, and `allowsApprove` rights consistently with the agent overview and selector, disabling unauthorized settings, New session, and agent actions while preserving open behavior when an agent declares no rights.

## Owning primitive or boundary

`ui/conversation/agent/AgentSessionContent.kt`, `ui/conversation/agent/AgentItemTimelineRow.kt`, `ui/conversation/agent/AgentRequestSender.kt`
