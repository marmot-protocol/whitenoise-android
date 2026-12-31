# BlockedAgentChromeCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/BlockedAgentChromeCoverageTest.kt)

## Invariant

Blocked or unresolved kind-1201 agent senders cannot populate live conversation chrome (running/waiting bar, subagent bar, agent menu Stop, slash commands, composer selector, or agent overview), including when seeded from the roster's known agents, or expose interactive timeline approval controls; unblocked agents surface normally once an account-bound block-list snapshot loads.

## Owning primitive or boundary

`state/BlockList.kt` `isBlockedOrUnresolved` and `ui/conversation/agent/` (`AgentRunningBar.kt`, `AgentSubagentBar.kt`, `AgentComposerStop.kt`, `AgentSessionCommands.kt`, `AgentSelectorLoader.kt`, `AgentOpeningReads.kt`, `AgentOverviewLoader.kt`, `AgentItemTimelineRow.kt`, `AgentRosterAgents.kt`)
