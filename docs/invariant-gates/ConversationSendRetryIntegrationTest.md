# ConversationSendRetryIntegrationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ConversationSendRetryIntegrationTest.kt)

## Invariant

Native durable acceptance, including readmission after a definite failure and retry of a committed, unpublished text, never waits for a host convergence pass or blocks the next send on that pass. Committed retries do not readmit the message. Canonical publication projections settle each pending row once.

## Owning primitive or boundary

`state/ConversationController.kt` send and retry completion; `state/DurableLocalSends.kt` admission
