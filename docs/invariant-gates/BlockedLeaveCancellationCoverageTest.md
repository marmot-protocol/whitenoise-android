# BlockedLeaveCancellationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/BlockedLeaveCancellationCoverageTest.kt)

## Invariant

While MDK blocks this account's leave, the chat and Chat Info show Cancel leave. It works only while MDK's conversation window grants the cancellation, and it stays visible but disabled until then. A details read that leaves the leave out changes nothing. Refresh appears only when MDK reported the leave as over, or accepted the cancellation, and the members are still unread. An accepted cancellation is never sent twice. An opening window, a failed read or a conversation of another account or chat never cancels a leave.

## Owning primitive or boundary

`BlockedLeave` and `blockedLeaveNotice` in `state/ConversationControllerBlockedLeave.kt`. `noticeFollowsMarmotKitInEveryState` holds the whole table. `BlockedLeaveNoticeTest` checks the chat notice and the Chat Info screen themselves.
