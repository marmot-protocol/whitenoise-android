# NotificationPreviewRestartTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationPreviewRestartTest.kt)

## Invariant

The blocked Mark read instruction survives a live card refresh, preview redaction and a silent correction of the same message, on regular and hidden cards. A successor carries only the exact original message text in its history. Removing the blocked message clears its instruction from the card and from its public version.

## Owning primitive or boundary

`NotificationMarkReadNotice.render`, `NotificationMarkReadNotice.clear`, `keepMarkReadNotice`, `NotificationCardPublisher.existingConversationMessages`, and `notificationWithoutPreview`.
