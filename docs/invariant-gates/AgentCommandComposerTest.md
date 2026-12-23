# AgentCommandComposerTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/core/agent/AgentCommandComposerTest.kt)

## Invariant

Peer-supplied agent slash commands pass single-token name validation, metadata sanitization and the 256-command per-session cap across `sanitizeSets`, `filter` and `insert`; unsafe command tokens are dropped from filtered results and refused by draft insertion. Session parsing and composer list/row capping are exercised by `AgentItemDetailsParserTest` and `ComposerAgentCommandsTest`.

## Owning primitive or boundary

`core/agent/AgentCommandComposer.kt` (`sanitizeSets`, `filter`, `insert`, `activeQuery`)
