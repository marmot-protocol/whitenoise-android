# AgentFailureNotificationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AgentFailureNotificationTest.kt)

## Invariant

A failed agent run alerts once, without the agent's own text. Its notification stays, on the message card or the mention card, until the user reads the chat after the alert, or the run is hidden, removed or no longer failed.

Mark read, Reply, and quick reaction on a failed-run notification must mark the chat read through the chat's newest message when the notification was posted (when not older than the run), and never a later one. That rule must hold after an app process restart, while quick reactions still target the failed run and Reply still validates against it before posting in the chat.

## Owning primitive or boundary

`isAgentFailureEntryShowable` in `state/AgentFailureNotification.kt`, given the card entries `reconcileConversationCards` reads
