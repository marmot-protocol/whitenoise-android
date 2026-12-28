# AgentFirstFrameMarkTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentFirstFrameMarkTest.kt)

## Invariant

Before its session read lands, the composer's agent button takes its lab mark from the agent's newest session row in a loaded window that reaches the newest row, however many newer rows the agent has, so a Gemini or Antigravity session shows the Gemini mark on the first composition even before a model is named, whether Antigravity reports `antigravity` or `antigravity-acp-server`. The agent's exact model text follows the same rule, so the text and the mark always agree. It never uses another sender's, a deleted or an older window's row, keeps the mark and model it showed when the window moves or the same session's read names no model, keeps the Gemini mark on a replaced Antigravity session without a model, and starts a different harness's replaced session from its own data. The chat's agent list includes an agent in the same composition its rows load.

## Owning primitive or boundary

`ui/conversation/agent/AgentWindowMarks.kt` (`windowAgentMarks`, `rememberWindowAgentMarks`), `ui/conversation/agent/AgentComposerSelector.kt` (`rememberAgentSelectorEntries`), `ui/conversation/agent/AgentLab.kt` (`agentLabFor`, `agentMarkFor`), `ui/conversation/agent/AgentActivitySheet.kt`
