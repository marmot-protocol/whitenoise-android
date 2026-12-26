# SubagentThreadHeaderReadTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/SubagentThreadHeaderReadTest.kt)

## Invariant

The task above an open subagent thread stays when a read fails. It disappears when a read finds it deleted. Another thread starts without the previous thread's task.

## Owning primitive or boundary

`rememberSubagentThreadTask` in `ui/conversation/agent/AgentSubagentThread.kt`
