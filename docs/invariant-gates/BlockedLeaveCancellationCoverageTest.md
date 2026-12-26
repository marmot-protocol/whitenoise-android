# BlockedLeaveCancellationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/BlockedLeaveCancellationCoverageTest.kt)

## Invariant

While MDK blocks this account's leave, the chat and Chat Info offer Cancel leave whenever MDK's conversation window does. A details read that leaves the leave out does not turn it into Refresh, and an accepted cancellation is never sent twice. An opening window, a failed read or a conversation of another account or chat never cancels a leave.

## Owning primitive or boundary

`canCancelBlockedLeave` in `state/ConversationController.kt` and the window answer in `state/ConversationControllerBlockedLeave.kt`
