# NotificationCandidateRetryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/NotificationCandidateRetryTest.kt)

## Invariant

A notification whose read state cannot be read is not posted. While one of 64 places is free, the state is read again up to four times, and the first read that succeeds decides. After that, or when no place is free, the notification is withheld. When only the "Delete for me" list cannot be opened, an unread message gets at most one further read after 1 second; if the list still cannot be opened, a notification without sender, chat name, or text is posted (`NotificationUnreadableHideListTest`). Opening or leaving the app or opening another chat interrupts at most one of those reads. A notification whose first post is turned down for one of those reasons waits too. A message that arrives while the lock screen shows gets no notification. Reads are skipped while the lock screen shows, and a waiting notification is withheld if it still shows at the last read. Opening the message's own chat ends the wait, even if the chat is left again. Muting the chat, deleting the message, and switching or removing the account also end the wait. Removing expired disappearing messages from the chat does not end the wait unless the waiting message itself was removed. When such a removal turns down a write, another read follows if one is left, so a removal during the last read's write loses the notification. A reaction that waited through such a removal posts without the text it quoted.

## Owning primitive or boundary

`postInitialNotificationUpdate` in `state/NotificationCandidateRetry.kt`
