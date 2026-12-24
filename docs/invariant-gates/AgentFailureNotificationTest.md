# AgentFailureNotificationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AgentFailureNotificationTest.kt)

## Invariant

A failed agent run alerts once, without the agent's own text. Its notification stays, on the message card or the mention card, until the user reads the chat after the alert, or the run is hidden, removed or no longer failed.

## Owning primitive or boundary

`isAgentFailureEntryShowable` in `state/AgentFailureNotification.kt`, given the card entries `reconcileConversationCards` reads
