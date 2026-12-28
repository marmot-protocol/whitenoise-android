# PollConversationActionsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/PollConversationActionsTest.kt)

## Invariant

A poll has at most one native vote in flight. The newest selection survives controller replacement and follows the held vote once, after a fresh deadline and permission check. An unknown result is never resent, and an account wipe drops the queued follow-up even while the first vote is held. `PollVoteContinuityTest` exercises the same rules through the production row.

## Owning primitive or boundary

`state/PollVoteQueue.kt` and `submitPollSelection` in `state/PollConversationActions.kt`
