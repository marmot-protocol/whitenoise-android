# OutgoingSecretDispatchRefusalTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/OutgoingSecretDispatchRefusalTest.kt)

## Invariant

Dictation, notification replies, polls, agent answers and agent settings that contain a private key are refused before transport. An answer to a question that asked for a secret still sends to an eligible chat, and public keys, links and hashes are never refused. The poll refusal is tested in [PollConversationActionsTest](../../app/src/test/java/dev/ipf/whitenoise/android/state/PollConversationActionsTest.kt).

## Owning primitive or boundary

`core/OutgoingSecretDetector.kt`, `state/AgentRequestSecretGuard.kt`, `state/PollConversationActions.kt`
