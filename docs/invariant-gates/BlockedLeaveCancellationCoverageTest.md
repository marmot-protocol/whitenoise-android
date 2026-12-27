# BlockedLeaveCancellationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/BlockedLeaveCancellationCoverageTest.kt)

## Invariant

While MDK blocks this account's leave, the chat and Chat Info show Cancel leave. It works only while MDK's conversation window grants the cancellation, and it stays visible but disabled until then. Once the group reports that the departure has resumed, both screens hide Cancel leave and Refresh even if the previous window still permits cancellation. A details read that leaves the leave out changes nothing. Refresh appears only when MDK reported the leave as over, or accepted the cancellation, and the members are still unread. An accepted cancellation is never sent twice. A cancellation that returned an error counts as done only when MDK turned LEFT back into a member, whatever an older window still says. That window's permissions no longer count then. An opening window, a failed read or a conversation of another account or chat never cancels a leave.

## Owning primitive or boundary

`BlockedLeave` and `blockedLeaveNotice` in `state/ConversationControllerBlockedLeave.kt`. `noticeFollowsMarmotKitInEveryState` holds the whole table of notices, `memberReadEndsTheLeaveOnlyWithProof` the table of member reads. `BlockedLeaveNoticeTest` checks the chat notice and the Chat Info screen themselves.
